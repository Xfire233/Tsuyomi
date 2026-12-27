/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.graphics.Bitmap
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.media.api.*
import org.tsuyomi.core.database.RoomUpdateStore
import org.tsuyomi.core.network.*
import org.tsuyomi.core.display.*
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.core.ui.components.TsuyomiNavigation
import org.tsuyomi.core.ui.layout.TsuyomiWindowSize
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.core.webview.ControlledWebLoginSession
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.reader.ForumReaderAction
import org.tsuyomi.feature.reader.ForumReaderBinding
import org.tsuyomi.feature.reader.ReaderScreen
import org.tsuyomi.feature.settings.ReaderDefaultsScreen
import org.tsuyomi.feature.reader.navigationTargets
import org.tsuyomi.feature.reader.select
import org.tsuyomi.reader.engine.*
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.locator.bookmarkPositionKey
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.librarydomain.UpdateCadence
import org.tsuyomi.shared.librarydomain.UpdatePolicy
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.*
import kotlin.coroutines.resume

/** Requires frozen external provider inputs. The Android repository contains NO copied extension JS/policy/data. */
@RunWith(AndroidJUnit4::class)
internal class ForumReaderProviderInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun admittedDetailDirectoryObservationFeedsInitialAuthorChapterWithoutSecondPageOneGet() =
        exerciseAdmittedAuthorChapter { _, _ -> }

    @Test
    fun imageOnlyAdjacentTurnRetainsOriginThroughBackFailureOfflineMissAndReadyRetry() {
        val targetUrl = "https://bbs.yamibo.com/data/attachment/forum/blocked-landing.png"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val rejectDecode = CompletableDeferred<Unit>()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val offlineReads = java.util.concurrent.atomic.AtomicInteger()
        val ready = CoverUiState.Ready(Bitmap.createBitmap(100, 180, Bitmap.Config.ARGB_8888))
        val repository = object : CoverRepository {
            override fun cached(request: CoverRequest): CoverUiState.Ready? = null
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                throw AssertionError("A turn cannot download a chapter")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? {
                admission()
                if (request.transportUrl == targetUrl) offlineReads.incrementAndGet()
                return null
            }
            override fun observe(request: CoverRequest): kotlinx.coroutines.flow.Flow<CoverUiState> = kotlinx.coroutines.flow.flow {
                if (request.transportUrl != targetUrl) { emit(ready); return@flow }
                (request.sourceReference as SourceMediaReference.Forum).admission()
                when (attempts.incrementAndGet()) {
                    1 -> {
                        entered.complete(Unit)
                        withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                        emit(ready)
                    }
                    2 -> {
                        rejectDecode.await()
                        emit(CoverUiState.Failed(CoverFailureReason.DECODE_FAILED, request.fallback))
                    }
                    3 -> throw SourceException(SourceErrorCode.NETWORK_TIMEOUT,
                        SourceDiagnostic("landing-timeout", "forum-reader", "image-timeout"))
                    else -> emit(ready)
                }
            }
        }
        exerciseAdmittedAuthorChapter(imageLanding = targetUrl) { flow, reader ->
            val origin = requireNotNull(reader.state)
            val targetLabel = requireNotNull(origin.acceptedCatalogue).entries.single { it.candidate.startPid == "9004" }.candidate.label
            val installed = requireNotNull(flow.operationPackage)
            val book = reader.summary.identity
            val media = SourceCoverCacheState(repository, book.sourceId, installed.packageSha256, reader.credentialPartition)
            reader.bindMedia(media)
            val imageEpoch = reader.imageGeneration
            val environment = DisplayEnvironment(
                preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
                effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
                detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
                effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L)
            val visible = androidx.compose.runtime.mutableStateOf(true)
            withContext(Dispatchers.Default) {
                composeRule.setContent {
                    if (visible.value) DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val scope = rememberCoroutineScope()
                        val state = requireNotNull(reader.state)
                        val generation = reader.imageGeneration
                        ReaderScreen(document = state.document, bookIdentity = book, loading = state.loading,
                            failure = reader.mountedFailure, restoredLocator = state.locator, restorationGeneration = state.documentGeneration,
                            navigationTargets = emptyList(), currentContentId = requireNotNull(state.document).identity.contentId,
                            bookmarks = emptyList(), onToggleBookmark = {}, onRemoveBookmark = {}, onSelectBookmark = {},
                            onReturnToOrigin = {}, requestedFlow = "paged", hasFlowOverride = false, onFlowOverrideChanged = {},
                            onSelectContent = { error("Forum handoff escaped its binding") }, onNavigateLink = {}, onNavigateUp = {},
                            imageStates = reader.imageStates, imageVisibilityGeneration = generation,
                            onImageVisible = { reader.loadImage(it, media, scope) }, onImageHidden = { reader.hideImage(it, generation) },
                            onRetryImage = { reader.loadImage(it, media, scope, retry = true) }, onLocatorChanged = { _, _ -> },
                            onRetry = { reader.retry(scope, installed, false) }, onUseOfflineCache = { reader.retry(scope, installed, true) },
                            onOpenVerification = {}, onDismissFailure = reader::dismissFailure,
                            forum = ForumReaderBinding(state) { reader.dispatch(scope, it) })
                    } }
                }
                try {
                    composeRule.waitUntil(10_000) { reader.mountedDocumentGeneration == origin.documentGeneration }
                    composeRule.onNodeWithText("下一章").performClick()
                    composeRule.waitUntil(10_000) { entered.isCompleted }
                    composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertIsDisplayed()
                    pressBack()
                    release.complete(Unit)
                    composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertDoesNotExist()
                    composeRule.runOnIdle {
                        assertSame(origin.document, reader.state?.document)
                        assertEquals(imageEpoch, reader.imageGeneration)
                    }
                    composeRule.onNodeWithText("下一章").performClick()
                    composeRule.waitUntil(10_000) { attempts.get() == 2 }
                    composeRule.onNodeWithTag("reader-content-surface").performKeyInput {
                        keyDown(androidx.compose.ui.input.key.Key.PageUp)
                        keyUp(androidx.compose.ui.input.key.Key.PageUp)
                    }
                    rejectDecode.complete(Unit)
                    composeRule.waitUntil(10_000) { reader.state?.failure?.imageFailure == ForumImageFailure.DECODE }
                    composeRule.onNodeWithText("下一章未能打开").assertIsDisplayed()
                    composeRule.onNodeWithText("「$targetLabel」：图片解码失败", substring = true).assertIsDisplayed()
                    composeRule.onNodeWithText("网站未返回", substring = true).assertDoesNotExist()
                    composeRule.onNodeWithText("另有 1 次翻页未执行", substring = true).assertIsDisplayed()
                    composeRule.runOnIdle {
                        assertNull(reader.mountedFailure)
                        assertSame(origin.document, reader.state?.document)
                        assertEquals(imageEpoch, reader.imageGeneration)
                    }
                    composeRule.onNodeWithText("使用已有离线缓存").performClick()
                    composeRule.waitUntil(10_000) { offlineReads.get() == 1 && reader.state?.loading == false }
                    composeRule.onNodeWithText("「$targetLabel」：离线缓存中没有可用的图片", substring = true).assertIsDisplayed()
                    composeRule.onNodeWithText("使用已有离线缓存").assertIsNotEnabled()
                    composeRule.onNodeWithText("另有 1 次翻页未执行", substring = true).assertIsDisplayed()
                    assertEquals(2, attempts.get())
                    composeRule.onNodeWithText("联网重试").performClick()
                    composeRule.waitUntil(10_000) { reader.state?.failure?.imageFailure == ForumImageFailure.TIMEOUT }
                    composeRule.onNodeWithText("「$targetLabel」：图片加载超时", substring = true).assertIsDisplayed()
                    composeRule.onNodeWithText("目录解析上限", substring = true).assertDoesNotExist()
                    composeRule.onNodeWithText("另有 1 次翻页未执行", substring = true).assertIsDisplayed()
                    composeRule.runOnIdle { assertSame(origin.document, reader.state?.document) }
                    composeRule.onNodeWithText("联网重试").performClick()
                    composeRule.waitUntil(10_000) { reader.mountedDocumentGeneration == origin.documentGeneration + 1 }
                    composeRule.runOnIdle {
                        val landed = requireNotNull(reader.state)
                        assertEquals("9004", (landed.unit as ForumReadingUnit.OwnerChapter).span.startPid)
                        val image = requireNotNull(landed.document).blocks.first().nestedBlocks().filterIsInstance<ReaderBlock.Image>().first()
                        assertSame(ready, reader.imageStates[image.blockId])
                        assertEquals(4, attempts.get())
                    }
                } finally {
                    release.complete(Unit)
                    rejectDecode.complete(Unit)
                    composeRule.runOnIdle { visible.value = false }
                    composeRule.waitForIdle()
                }
            }
        }
    }

    @Test
    fun adjacentLayoutBackPreservesMountedAuthorChapterAndControls() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        exerciseAdmittedAuthorChapter(prepareAdjacent = { _, _, _, _ ->
            entered.complete(Unit)
            withContext(kotlinx.coroutines.NonCancellable) { release.await() }
        }) { _, reader ->
            val origin = requireNotNull(reader.state)
            val document = requireNotNull(origin.document)
            val locator = requireNotNull(origin.locator)
            val images = reader.imageGeneration
            coroutineScope {
                reader.dispatch(this, ForumReaderAction.ObservedLocator(origin.documentGeneration, document, locator, locator.precision))
                reader.dispatch(this, ForumReaderAction.Adjacent(true))
                try {
                    withTimeout(10_000) { entered.await() }
                    assertTrue(reader.state?.document === document)
                    assertEquals(images, reader.imageGeneration)
                    reader.dispatch(this, ForumReaderAction.ControlsVisible(true))
                    reader.dispatch(this, ForumReaderAction.Cancel)
                } finally { release.complete(Unit) }
            }
            val kept = requireNotNull(reader.state)
            assertTrue(kept.document === document)
            assertEquals(origin.unit, kept.unit)
            assertEquals(locator, kept.locator)
            assertEquals(origin.documentGeneration, reader.mountedDocumentGeneration)
            assertEquals(images, reader.imageGeneration)
            assertTrue(kept.controlsVisible)
            assertFalse(kept.loading)
            assertNull(library.progress(reader.summary.identity))
        }
    }

    @Test
    fun failedAdjacentAuthorChapterRetriesTheSameEntryOnline() = retryAuthorChapter(offline = false)

    @Test
    fun failedAdjacentAuthorChapterRetriesTheSameEntryOffline() = retryAuthorChapter(offline = true)

    private fun retryAuthorChapter(offline: Boolean) {
        var timeout = true
        exerciseAdmittedAuthorChapter(prepareAdjacent = { document, header, presentation, replies ->
            if (timeout) throw SourceException(SourceErrorCode.NETWORK_TIMEOUT,
                SourceDiagnostic("target-failure", "forum-reader", "timeout"))
            org.tsuyomi.feature.reader.precomputeReaderLayoutItems(context, document, header, presentation, replies)
        }) { flow, reader ->
            val origin = requireNotNull(reader.state)
            val first = origin.unit as ForumReadingUnit.OwnerChapter
            val entries = requireNotNull(origin.acceptedCatalogue).entries
            val targetPid = entries.single { it.candidate.entryId == first.entryId }.candidate.nextStartPid
            val next = entries.single { it.candidate.startPid == targetPid }.candidate.entryId
            coroutineScope { reader.dispatch(this, ForumReaderAction.Adjacent(true)) }
            val ticket = requireNotNull(reader.state?.adjacentTicket)
            assertEquals(entries.single { it.candidate.entryId == next }.candidate.label, ticket.targetLabel)
            assertEquals(SourceErrorCode.NETWORK_TIMEOUT, reader.mountedFailure?.code)
            assertTrue(origin.document === reader.state?.document)
            timeout = false
            coroutineScope { reader.retry(this, flow.operationPackage, offline) }
            val landed = requireNotNull(reader.state)
            assertNull(reader.mountedFailure)
            assertNull(landed.failure)
            assertTrue(ticket === landed.adjacentTicket)
            assertEquals(next, (landed.unit as ForumReadingUnit.OwnerChapter).entryId)
            assertEquals(forumOwnerContentId(next), landed.document?.identity?.contentId)
            assertEquals(targetPid, landed.locator?.blockId)
            assertNull(library.progress(reader.summary.identity))
        }
    }

    @Test
    fun forumCompletionSurvivesExitAndSameBookReselectionInsideRoom() =
        exerciseAdmittedAuthorChapter { flow, reader ->
            val state = requireNotNull(reader.state)
            val content = requireNotNull(state.document).identity.contentId
            val book = reader.summary
            assertNull(reader.submitCompletion(content, state.documentGeneration))
            assertTrue(library.completedChapterIds(book.identity).isEmpty())
            val locator = requireNotNull(state.locator)
            coroutineScope { reader.dispatch(this, ForumReaderAction.ObservedLocator(state.documentGeneration,
                requireNotNull(state.document), locator, locator.precision)) }
            withBlockedCompletionInsert(
                submit = { requireNotNull(reader.submitCompletion(content, state.documentGeneration)) },
                whileBlocked = {
                    reader.release()
                    flow.beginDetailSelection(book)
                },
            )
            assertEquals(setOf(content), library.completedChapterIds(book.identity))
            assertTrue(flow.completedChapterIds.isEmpty())
            assertNull(library.progress(book.identity))
        }

    @Test
    fun ordinaryCompletionRollsBackNewMetadataAndChapterOnAuthorityRetirement() = runBlocking(Dispatchers.Main) {
        val installed = installFixture()
        val book = summary(installed.manifest.sourceId.value, "retired-completion", "Completion")
        controller { FakeSession() }.use { flow ->
            flow.open(installed)
            flow.beginDetailSelection(book)
            assertNull(library.book(book.identity))
            withBlockedCompletionInsert(
                submit = { flow.submitReaderObservation { flow.markChapterCompleted(book.identity, "one") } },
                whileBlocked = { flow.modern.retire() },
            )
            assertNull(library.book(book.identity))
            assertTrue(library.completedChapterIds(book.identity).isEmpty())
        }
    }

    private suspend fun withBlockedCompletionInsert(submit: () -> kotlinx.coroutines.Job, whileBlocked: () -> Unit) {
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        queryObserver = { sql ->
            if (sql.startsWith("INSERT", ignoreCase = true) && sql.contains("completed_chapters", ignoreCase = true)) {
                entered.complete(Unit)
                check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val receipt = try {
            val job = submit()
            withTimeout(10_000) { entered.await() }
            whileBlocked()
            job
        } finally {
            queryObserver = null
            release.countDown()
        }
        withTimeout(10_000) { receipt.join() }
    }

    private fun exerciseAdmittedAuthorChapter(
        prepareAdjacent: (suspend (ReaderDocument, Boolean, List<ForumPostPresentation>, Set<String>) -> Unit)? = null,
        imageLanding: String? = null,
        mounted: suspend (SourceFlowController, ForumReaderRouteOwner) -> Unit,
    ) = runBlocking {
        val external = externalProvider()
        val input = if (imageLanding == null) external else external.copy(page2 = JSONObject(external.page2.decodeToString()).apply {
            val post = getJSONObject("Variables").getJSONArray("postlist").getJSONObject(0)
            assertEquals("9004", post.getString("pid"))
            post.put("message", "<img src='$imageLanding' alt='Landing' width='100' height='180'>")
        }.toString().encodeToByteArray())
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val gateway = SourceGatewayFactory.create(context, pkg, transport(input, requests) {}, directActionTokens)
                val sdk = SourceExtensionClient.open(pkg, gateway, nativeReadLease = { operation, identity, chapter ->
                    flow.modern.nativeReadLease(pkg, operation, identity, chapter)
                })
                ExtensionSourceFlowSession(sdk, { throw AssertionError("Native directory cannot open browser verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val models = ViewModelStore()
            val lifecycle = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
            val nav = NavHostController(context).apply {
                setLifecycleOwner(lifecycle); setViewModelStore(models)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Detail) { composable(Routes.Detail) {}; composable(Routes.Reader) {} }
            }
            val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
            val summary = SourceBookSummary(book, "Admitted author directory", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            fun physicalPageOneGets() = requests.count { request ->
                val query = query(request.url)
                query["module"] == "viewthread" && query["authorid"] == null && query["page"] == "1"
            }
            try {
                flow.open(installed); flow.prepareBook(summary)
                val directory = withSourceNativeReadOperation {
                    assertTrue(flow.requestDetail(summary) is SourceBookState.Content)
                    flow.requestDirectory(summary)
                }
                assertTrue(directory is SourceBookState.Content)
                val admittedDirectory = (directory as SourceBookState.Content<SourceDirectory>).value
                assertEquals(SourceDirectoryUnit.CHAPTER, admittedDirectory.unit)
                val rows = admittedDirectory.chapters
                assertTrue(rows.isNotEmpty())
                assertFalse(admittedDirectory.supportsDetailCache(forum = true))
                assertEquals(ChapterCacheResult.FAILED, flow.cacheChapter(summary, rows.first(), directory = admittedDirectory))
                assertEquals(1, physicalPageOneGets())
                openForumReader(nav, flow, installed, summary)
                val entry = requireNotNull(nav.currentBackStackEntry)
                val original = forumReaderRouteOwner(entry, flow)
                val reader = if (prepareAdjacent == null) original else {
                    original.release()
                    ForumReaderRouteOwner(flow, entry.savedStateHandle, prepareAdjacent)
                }
                reader.bindMedia(SourceCoverCacheState(null, book.sourceId, installed.packageSha256, reader.credentialPartition))
                reader.start(installed)
                assertNull(reader.failure)
                val state = requireNotNull(reader.state)
                assertNull(state.failure)
                val catalogue = requireNotNull(state.acceptedCatalogue)
                assertEquals(catalogue.entries.map { forumOwnerContentId(it.candidate.entryId) }, rows.map { it.chapterId })
                val unit = state.unit as ForumReadingUnit.OwnerChapter
                assertEquals(unit.span.startPid, (state.document!!.blocks.first() as ReaderBlock.Post).postId)
                assertEquals(1, physicalPageOneGets())
                assertNull(library.progress(book)) // Preparation is not a mounted reading visit.
                assertTrue(library.readerHistoryEntries().isEmpty())
                try { mounted(flow, reader) } finally { if (reader !== original) reader.dispose() }
            } finally { models.clear(); flow.close() }
        }
    }

    @Test
    fun cachedOwnerContinueRediscoversAdmittedDirectoryOrderButOfflineRejectsStaleProof() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val sdk = SourceExtensionClient.open(pkg,
                    SourceGatewayFactory.create(context, pkg, transport(input, requests) {}, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                ExtensionSourceFlowSession(sdk, { throw AssertionError("Cached Continue cannot open browser verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val models = ViewModelStore()
            val lifecycle = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
            val nav = NavHostController(context).apply {
                setLifecycleOwner(lifecycle); setViewModelStore(models)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Detail) { composable(Routes.Detail) {}; composable(Routes.Reader) {} }
            }
            val book = BookIdentity.Remote(installed.manifest.sourceId.value, "86420")
            val summary = SourceBookSummary(book, "Cached owner Continue", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            var seedOwner: InstalledForumReaderSource? = null
            var restoring: ForumReaderRouteOwner? = null
            fun pageOneGets() = requests.count {
                val parameters = query(it.url)
                parameters["module"] == "viewthread" && parameters["authorid"] == null && parameters["page"] == "1"
            }
            try {
                flow.open(installed); flow.prepareBook(summary)
                val source = flow.captureForumSource(installed, book).also { seedOwner = it }
                val observed = source.load(ForumPageTarget.PhysicalPage(1), false, source.limits.deadlineMillis, source.captureOperation())
                assertEquals(2, observed.candidates.size)
                // One frozen signed producer cannot replay two parser versions. Retain the older
                // normalized display order, leaving the actual body, provenance and PID chain intact.
                val older = observed.copy(candidates = observed.candidates.sortedByDescending { it.displayOrder }
                    .mapIndexed { index, candidate -> candidate.copy(displayOrder = index) })
                val lease = source.lease(older)
                val media = SourceCoverCacheState(null, book.sourceId, installed.packageSha256, source.credentialPartition)
                val store = flow.forumStore(source, media, summary.canonicalUrl)
                suspend fun retainPage(page: ForumPageResult) {
                    val operation = source.captureOperation()
                    store.writePage(lease, page, ForumCacheWriteFence(lease, 1, 0,
                        networkAdmission = { operation.admitNetwork() }, commit = { operation.commit(it) }) { source.isCurrent(lease) })
                }
                retainPage(older)
                openForumReader(nav, flow, installed, summary)
                val savedState = requireNotNull(nav.currentBackStackEntry).savedStateHandle
                val original = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
                original.bindMedia(media); original.start(installed)
                assertNull(original.mountedFailure)
                val initial = requireNotNull(original.state)
                val oldCatalogue = requireNotNull(initial.acceptedCatalogue)
                assertEquals(older.candidates, oldCatalogue.entries.map { it.candidate })
                val owner = initial.unit as ForumReadingUnit.OwnerChapter
                val document = requireNotNull(initial.document)
                val session = ReaderDocumentSession(document, initial.locator, ReaderPresentation.SCROLL)
                session.navigateToBlock(document.blocks.indexOfFirst { (it as? ReaderBlock.Post)?.postId == "9003" }, 4)
                val saved = session.capture(Instant.parse("2026-11-07T00:00:01Z"))
                assertEquals("9003", saved.blockId)
                assertEquals(4, saved.characterOffset)
                coroutineScope {
                    val earlier = saved.copy(characterOffset = 3, capturedAt = Instant.parse("2026-11-07T00:00:00Z"))
                    val first = CompletableDeferred<Boolean>()
                    val second = CompletableDeferred<Boolean>()
                    SourceGatewayFactory.withSourcePublication(context) {
                        withContext(Dispatchers.Main.immediate) {
                            for ((position, result) in listOf(earlier to first, saved to second)) {
                                original.dispatch(this@coroutineScope, ForumReaderAction.ObservedLocator(
                                    initial.documentGeneration, document, position, LocatorPrecision.EXACT))
                                // Start on Main like the surface, but outside the lock holder's publication context.
                                this@coroutineScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                    result.complete(original.commitObservation(position, LocatorPrecision.EXACT, initial.documentGeneration))
                                }
                            }
                            original.dispatch(this@coroutineScope, ForumReaderAction.ControlsVisible(!initial.controlsVisible))
                            original.release() // Both accepted observations are still waiting for publication.
                            flow.beginDetailSelection(summary.copy(identity = BookIdentity.Remote(book.sourceId, "86421"),
                                canonicalUrl = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86421"))
                        }
                    }
                    withTimeout(10_000) { assertTrue(first.await()); assertTrue(second.await()) }
                }
                val progress = requireNotNull(library.progress(book))
                assertEquals(saved, progress.locator)
                assertNull(flow.selectedReadingProgress)
                assertNull(library.progress(BookIdentity.Remote(book.sourceId, "86421")))
                flow.prepareBook(summary)
                val history = library.readerHistoryEntries()

                val beforeDetail = pageOneGets()
                val directory = withSourceNativeReadOperation { flow.requestDirectory(summary) }
                assertTrue(directory is SourceBookState.Content)
                val rows = (directory as SourceBookState.Content<SourceDirectory>).value.chapters
                assertEquals(beforeDetail + 1, pageOneGets())
                val admitted = requireNotNull(store.readPage(lease, 1))
                assertEquals(observed.candidates, admitted.candidates)
                assertEquals(older.document, admitted.document)
                assertEquals(older.catalogueSource, admitted.catalogueSource)
                assertEquals(older.candidates.associate { it.entryId to it.nextStartPid }, admitted.candidates.associate { it.entryId to it.nextStartPid })
                assertNotEquals(oldCatalogue.dependencies.single(), forumPageDependency(admitted))
                assertEquals(oldCatalogue, store.readCatalogue(lease))

                val beforeOffline = requests.size
                val offline = ForumReaderRouteOwner(flow, savedState).also { restoring = it }
                offline.bindMedia(media); offline.start(installed, offline = true)
                assertEquals(ForumFailureKind.STALE, offline.state?.failure?.kind)
                assertEquals("catalogue-dependency", offline.state?.failure?.reason)
                assertNull(offline.state?.document)
                assertNull(offline.state?.locator)
                assertEquals(beforeOffline, requests.size)
                assertEquals(progress, library.progress(book))
                assertEquals(history, library.readerHistoryEntries())
                offline.release()

                val beforeOnline = pageOneGets()
                val online = ForumReaderRouteOwner(flow, savedState).also { restoring = it }
                online.bindMedia(media); online.start(installed, offline = false)
                assertNull(online.mountedFailure)
                val resumed = requireNotNull(online.state)
                assertNull(resumed.failure)
                assertEquals(owner.entryId, (resumed.unit as ForumReadingUnit.OwnerChapter).entryId)
                assertEquals(owner.span.orderedOwnerPids, (resumed.unit as ForumReadingUnit.OwnerChapter).span.orderedOwnerPids)
                val resumedDocument = requireNotNull(resumed.document)
                assertEquals(document.blocks, resumedDocument.blocks)
                assertEquals(document.anchors, resumedDocument.anchors)
                assertEquals(document.title, resumedDocument.title)
                assertEquals(document.kind, resumedDocument.kind)
                assertNotEquals(document.identity.revision, resumedDocument.identity.revision)
                val position = requireNotNull(resumed.locator)
                assertEquals(saved.document.contentId, position.document.contentId)
                assertEquals(saved.blockId, position.blockId)
                assertEquals(saved.textAnchorDigest, position.textAnchorDigest)
                assertEquals(saved.characterOffset, position.characterOffset)
                assertEquals(saved.capturedAt, position.capturedAt)
                assertEquals(LocatorPrecision.EXACT, position.precision)
                val currentCatalogue = requireNotNull(resumed.acceptedCatalogue)
                assertNotEquals(oldCatalogue.fingerprint, currentCatalogue.fingerprint)
                assertEquals(rows.map { it.chapterId }, currentCatalogue.entries.map { forumOwnerContentId(it.candidate.entryId) })
                assertEquals(listOf(forumPageDependency(admitted)), currentCatalogue.dependencies)
                assertEquals(beforeOnline, pageOneGets()) // No second initial/catalogue GET after Detail.
                assertEquals(progress, library.progress(book))
                assertEquals(history, library.readerHistoryEntries())
                online.release()

                // A usable physical body is not a substitute for the saved semantic owner chapter.
                val remaining = admitted.candidates.filterNot { it.entryId == owner.entryId }
                assertEquals(1, remaining.size)
                assertNull(remaining.single().nextStartPid)
                for (withoutOwner in listOf(
                    admitted.copy(candidates = emptyList(), catalogueSource = null),
                    admitted.copy(candidates = remaining),
                )) {
                    retainPage(withoutOwner)
                    // Reopen without reseeding: a replacement catalogue must not erase owner intent.
                    repeat(2) {
                        val beforeRejected = pageOneGets()
                        val rejected = ForumReaderRouteOwner(flow, savedState).also { restoring = it }
                        rejected.bindMedia(media); rejected.start(installed, offline = false)
                        assertEquals("owner-resume-content-unavailable", rejected.mountedFailure?.diagnostic?.safeCode)
                        assertNull(rejected.state?.document)
                        assertNull(rejected.state?.locator)
                        if (withoutOwner.candidates.isNotEmpty()) {
                            assertEquals(withoutOwner.candidates, requireNotNull(store.readCatalogue(lease)).entries.map { it.candidate })
                        }
                        assertEquals(beforeRejected, pageOneGets())
                        assertEquals(progress, library.progress(book))
                        assertEquals(history, library.readerHistoryEntries())
                        rejected.release()
                    }
                }

                // A first mounted decoration observation records the visit but cannot replace the exact body.
                retainPage(admitted)
                val visitor = ForumReaderRouteOwner(flow, savedState).also { restoring = it }
                visitor.bindMedia(media); visitor.start(installed)
                assertNull(visitor.mountedFailure)
                val visible = requireNotNull(visitor.state)
                val visibleDocument = requireNotNull(visible.document)
                val decoration = requireNotNull(visible.locator).copy(textAnchorDigest = null, characterOffset = null,
                    capturedAt = saved.capturedAt.plusSeconds(1))
                coroutineScope {
                    visitor.dispatch(this, ForumReaderAction.ObservedLocator(visible.documentGeneration, visibleDocument,
                        decoration, LocatorPrecision.DEGRADED))
                }
                assertTrue(visitor.flushMountedObservation())
                val visitedAt = requireNotNull(library.readerHistoryEntry(book)?.readerVisitedAt)
                assertTrue(visitedAt > requireNotNull(history.single { it.book.identity == book }.readerVisitedAt))
                assertEquals(progress, library.progress(book))
                assertFalse(visitor.flushMountedObservation())
                assertEquals(visitedAt, library.readerHistoryEntry(book)?.readerVisitedAt)
                visitor.release()

                // Seed the existing legacy/portable fallback shape. Admission must not compare its
                // absent PID/offset literally to the reconstructed, still-degraded mounted locator.
                val progressOnly = decoration.copy(blockId = null, capturedAt = saved.capturedAt.plusSeconds(2))
                library.saveProgress(ReadingProgress(book, progressOnly))
                flow.prepareBook(summary)
                val reads = requests.size
                repeat(2) { reopen ->
                    val degraded = ForumReaderRouteOwner(flow, savedState).also { restoring = it }
                    degraded.bindMedia(media); degraded.start(installed, offline = true)
                    assertNull(degraded.mountedFailure)
                    val next = requireNotNull(degraded.state)
                    assertEquals(owner.entryId, (next.unit as ForumReadingUnit.OwnerChapter).entryId)
                    val mounted = requireNotNull(next.document)
                    val session = ReaderDocumentSession(mounted, requireNotNull(next.locator), ReaderPresentation.SCROLL)
                    assertEquals(LocatorPrecision.DEGRADED, session.position.precision)
                    assertEquals(saved.blockId, session.position.locator.blockId)
                    assertEquals(4, session.position.characterOffset)
                    assertEquals(reads, requests.size)
                    if (reopen == 0) {
                        val recaptured = session.capture(progressOnly.capturedAt.plusSeconds(1))
                        coroutineScope {
                            degraded.dispatch(this, ForumReaderAction.ObservedLocator(next.documentGeneration, mounted,
                                recaptured, LocatorPrecision.DEGRADED))
                        }
                        assertTrue(degraded.flushMountedObservation())
                        assertEquals(recaptured, library.progress(book)?.locator)
                    }
                    degraded.release()
                }
            } finally { restoring?.release(); seedOwner?.close(); models.clear(); flow.close() }
        }
    }

    @Test
    fun admittedDetailDirectoryWithoutAuthorCatalogueKeepsPhysicalPageUnits() = runBlocking {
        val external = externalProvider()
        val physicalPage = JSONObject(external.page1.toString(Charsets.UTF_8)).apply {
            val posts = getJSONObject("Variables").getJSONArray("postlist")
            for (index in 0 until posts.length()) {
                // Retain the actual thread/page/owner evidence, but no post offers a catalogue link.
                posts.getJSONObject(index).put("message", "<p>Physical-only story body $index</p>")
            }
        }.toString().toByteArray(Charsets.UTF_8)
        val input = external.copy(page1 = physicalPage)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val sdk = SourceExtensionClient.open(pkg,
                    SourceGatewayFactory.create(context, pkg, transport(input, requests) {}, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                ExtensionSourceFlowSession(sdk, { throw AssertionError("Physical directory cannot open browser verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
            val summary = SourceBookSummary(book, "Physical directory", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            try {
                flow.open(installed); flow.prepareBook(summary)
                val result = withSourceNativeReadOperation { flow.requestDirectory(summary) }
                assertTrue(result is SourceBookState.Content)
                val directory = (result as SourceBookState.Content<SourceDirectory>).value
                assertEquals(SourceDirectoryUnit.PAGE, directory.unit)
                assertTrue(directory.chapters.size > 1)
                assertEquals(1, requests.size)
                assertTrue(flow.prepareDetail(book))
                val restored = (flow.directoryState as SourceBookState.Content<SourceDirectory>).value
                assertEquals(SourceDirectoryUnit.PAGE, restored.unit)
                assertEquals(directory.chapters, restored.chapters)
                assertEquals(1, requests.size)
                val target = directory.chapters.last()
                flow.prepareChapter(target)
                assertEquals(target, flow.selectedChapter)
                assertNull(library.progress(book))
            } finally { flow.close() }
        }
    }

    @Test
    fun deliberateRetryRefreshesRejectedCachedTopologyAndStillPrefersInitialAuthorCatalogue() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            var liveTopology = false
            val freshBody = "Body received only after deliberate initial recovery"
            val currentPage = JSONObject(input.page1.toString(Charsets.UTF_8)).apply {
                val first = getJSONObject("Variables").getJSONArray("postlist").getJSONObject(0)
                first.put("message", first.getString("message") + "<p>$freshBody</p>")
            }.toString().toByteArray(Charsets.UTF_8)
            val current = transport(input.copy(page1 = currentPage), requests) {}
            val previous = transport(input, requests) {}
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val gateway = SourceGatewayFactory.create(context, pkg, FixtureTransport { request ->
                    if (liveTopology) current.execute(request) else previous.execute(request)
                }, directActionTokens)
                val sdk = SourceExtensionClient.open(pkg, gateway, nativeReadLease = { operation, identity, chapter ->
                    flow.modern.nativeReadLease(pkg, operation, identity, chapter)
                })
                ExtensionSourceFlowSession(sdk, { throw AssertionError("Initial recovery cannot open browser verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val models = ViewModelStore()
            val lifecycle = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
            val nav = NavHostController(context).apply {
                setLifecycleOwner(lifecycle); setViewModelStore(models)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Detail) { composable(Routes.Detail) {}; composable(Routes.Reader) {} }
            }
            val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
            val summary = SourceBookSummary(book, "Changed physical topology", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            var seedOwner: InstalledForumReaderSource? = null
            fun pageOneGets() = requests.count {
                val parameters = query(it.url)
                parameters["module"] == "viewthread" && parameters["authorid"] == null && parameters["page"] == "1"
            }
            try {
                flow.open(installed); flow.prepareBook(summary)
                val source = flow.captureForumSource(installed, book).also { seedOwner = it }
                val operation = source.captureOperation()
                val observed = source.load(ForumPageTarget.PhysicalPage(1), false, source.limits.deadlineMillis, operation)
                // Retained host-normalized snapshot from when only physical page 1 existed.
                // The live producer below reports the actual later two-page topology and story boundary.
                val older = observed.copy(navigation = observed.navigation.copy(revision = "older-one-page-topology",
                    catalogueEntries = observed.navigation.catalogueEntries.filter { it.physicalPage == 1 }),
                    nextPhysicalPage = null, threadEnd = true)
                val lease = source.lease(older)
                val media = SourceCoverCacheState(null, book.sourceId, installed.packageSha256, source.credentialPartition)
                val store = flow.forumStore(source, media, summary.canonicalUrl)
                store.writePage(lease, older, ForumCacheWriteFence(lease, 1, 0,
                    networkAdmission = { operation.admitNetwork() }, commit = { operation.commit(it) }) { source.isCurrent(lease) })
                assertEquals(1, pageOneGets())
                liveTopology = true
                openForumReader(nav, flow, installed, summary)
                val entry = requireNotNull(nav.currentBackStackEntry)
                val reader = forumReaderRouteOwner(entry, flow)
                reader.bindMedia(media)
                reader.start(installed)
                val rejected = requireNotNull(reader.state)
                assertEquals(ForumFailureKind.STALE, rejected.failure?.kind)
                assertEquals("story-boundary-identity", rejected.failure?.reason)
                assertNull(rejected.document)
                assertEquals(1, pageOneGets()) // Ordinary entry retains the normalized-cache fast path.
                assertNotNull(entry.savedStateHandle.get<String>("source.reader.forum.lease"))
                assertNull(entry.savedStateHandle.get<Boolean>("source.reader.forum.catalogue"))
                coroutineScope { reader.retry(this, installed, offline = false) }
                assertNull(reader.failure)
                val recovered = requireNotNull(reader.state)
                assertNull(recovered.failure)
                assertTrue(recovered.unit is ForumReadingUnit.OwnerChapter)
                assertNotNull(recovered.navigation?.canonical(2))
                assertEquals(2, pageOneGets())
                assertTrue(recovered.document!!.blocks.any { it.canonicalAnchorText().contains(freshBody) })
                assertNull(library.progress(book))
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally { seedOwner?.close(); models.clear(); flow.close() }
        }
    }

    @Test
    fun visibleGalleryAdoptsForumPreloadFailureAcrossSameDocumentLocatorMovement() = galleryPreload(hideReplies = false)

    @Test
    fun replyOnlyImageStaysColdPastSpeculationWindowWhenHidden() = galleryPreload(hideReplies = true)

    private fun galleryPreload(hideReplies: Boolean) = runBlocking {
        val external = externalProvider()
        val input = if (!hideReplies) external else external.copy(page1 = JSONObject(external.page1.decodeToString()).apply {
            val posts = getJSONObject("Variables").getJSONArray("postlist")
            val image = posts.getJSONObject(2).getString("message")
            posts.getJSONObject(0).put("message", "<p>First owner post</p>")
            posts.getJSONObject(1).put("message", "<p>Only illustrated reply</p>$image")
            posts.getJSONObject(2).put("message", "<p>Owner continuation</p>")
        }.toString().encodeToByteArray())
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val gateway = SourceGatewayFactory.create(context, pkg, transport(input, requests) {}, directActionTokens)
                val sdk = SourceExtensionClient.open(pkg, gateway, nativeReadLease = { operation, identity, chapter ->
                    flow.modern.nativeReadLease(pkg, operation, identity, chapter)
                })
                ExtensionSourceFlowSession(sdk, { throw AssertionError("Media visibility cannot open verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val models = ViewModelStore()
            val lifecycle = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
            val nav = NavHostController(context).apply {
                setLifecycleOwner(lifecycle); setViewModelStore(models)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Detail) { composable(Routes.Detail) {}; composable(Routes.Reader) {} }
            }
            val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
            val summary = SourceBookSummary(book, "Gallery media lifetime", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val mediaRequests = mutableListOf<CoverRequest>()
            val repository = object : CoverRepository {
                override fun cached(request: CoverRequest): CoverUiState.Ready? = null
                override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                    throw AssertionError("Visibility cannot download a chapter")
                override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                    throw AssertionError("Online visibility cannot read another media path")
                override fun observe(request: CoverRequest): kotlinx.coroutines.flow.Flow<CoverUiState> = kotlinx.coroutines.flow.flow {
                    mediaRequests += request
                    emit(CoverUiState.Loading(request.fallback))
                    entered.complete(Unit)
                    release.await()
                    (request.sourceReference as SourceMediaReference.Forum).admission()
                    emit(CoverUiState.Failed(CoverFailureReason.NETWORK, request.fallback))
                }
            }
            val preferences = (context.applicationContext as TsuyomiApplication).readerPreferencesRepository
            val previous = preferences.forumReplies(book)
            try {
                preferences.setForumReplies(book, true)
                flow.open(installed); flow.prepareBook(summary)
                openForumReader(nav, flow, installed, summary)
                val reader = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
                val media = SourceCoverCacheState(repository, book.sourceId, installed.packageSha256, reader.credentialPartition)
                reader.bindMedia(media); reader.start(installed)
                val state = requireNotNull(reader.state)
                val document = requireNotNull(state.document)
                val image = document.blocks.asSequence().flatMap { it.nestedBlocks().asSequence() }
                    .filterIsInstance<ReaderBlock.Image>().first()
                val locator = ReaderDocumentSession(document, state.locator, ReaderPresentation.SCROLL).apply {
                    navigateToBlock(document.blocks.indexOfFirst { image in it.nestedBlocks() })
                }.capture(SOURCE_FLOW_TEST_TIME)
                assertEquals(LocatorPrecision.EXACT, locator.precision)
                val imageUrl = (image.resource as ReaderResourceRef.RemoteHttps).url
                reader.dispatch(this, ForumReaderAction.ObservedLocator(state.documentGeneration, document, locator, LocatorPrecision.EXACT))
                if (hideReplies) {
                    assertTrue(locator.blockId in state.replyPostIds)
                    reader.dispatch(this, ForumReaderAction.RepliesEnabled(false))
                    withTimeout(5_000) {
                        while (reader.state?.showReplies != false || reader.state?.loading != false || preferences.forumReplies(book) != false) {
                            assertNull(reader.mountedFailure)
                            kotlinx.coroutines.yield()
                        }
                    }
                    val hidden = requireNotNull(reader.state)
                    val prose = requireNotNull(hidden.document)
                    assertFalse(prose.blocks.any { root -> root.nestedBlocks().any { it is ReaderBlock.Image } })
                    val parked = ReaderDocumentSession(prose, hidden.locator, ReaderPresentation.SCROLL).capture(SOURCE_FLOW_TEST_TIME)
                    reader.dispatch(this, ForumReaderAction.ObservedLocator(hidden.documentGeneration, prose, parked, parked.precision))
                    reader.preloadAdjacent(this, true, media)
                    reader.loadImage(image, media, this)
                    kotlinx.coroutines.delay(800)
                    assertTrue(mediaRequests.isEmpty())
                    assertTrue(reader.imageStates.isEmpty())
                    assertEquals(locator, library.progress(book)?.locator)
                    reader.dispatch(this, ForumReaderAction.RepliesEnabled(true))
                    withTimeout(5_000) {
                        while (reader.state?.showReplies != true || preferences.forumReplies(book) != true) {
                            assertNull(reader.mountedFailure)
                            kotlinx.coroutines.yield()
                        }
                    }
                    assertEquals(locator.blockId, reader.state?.locator?.blockId)
                    return@withContext
                }
                reader.preloadAdjacent(this, true, media)
                withTimeout(5_000) { entered.await() }
                val imageGeneration = reader.imageGeneration
                reader.loadImage(image, media, this)
                // Cancels background preloading, but the now-visible selected image must survive.
                reader.selectLocator(this, locator)
                withTimeout(5_000) {
                    while (reader.state?.documentGeneration == state.documentGeneration || reader.state?.loading == true) {
                        assertNull(reader.state?.failure)
                        kotlinx.coroutines.yield()
                    }
                }
                assertNull(reader.state?.failure)
                assertEquals(document, reader.state?.document)
                assertEquals(imageGeneration, reader.imageGeneration)
                assertTrue(reader.imageStates[image.blockId] is CoverUiState.Loading)
                release.complete(Unit)
                withTimeout(5_000) {
                    while (reader.imageStates[image.blockId] !is CoverUiState.Failed) kotlinx.coroutines.yield()
                }
                assertEquals(1, mediaRequests.count { it.transportUrl == imageUrl })
                reader.loadImage(image, media, this, retry = true)
                withTimeout(5_000) {
                    while (mediaRequests.count { it.transportUrl == imageUrl } < 2) kotlinx.coroutines.yield()
                }
                assertEquals(2, mediaRequests.count { it.transportUrl == imageUrl })
                reader.hideImage(image, imageGeneration)
                assertFalse(reader.imageStates.containsKey(image.blockId))
                assertNull(library.progress(book))
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally {
                release.complete(Unit); models.clear(); flow.close(); repository.close()
                preferences.setForumReplies(book, previous)
            }
        }
    }

    @Test
    fun detailPhysicalRedownloadKeepsBothPagesOnFailureThenReopensOnlySelectedRevision() =
        exercisePhysicalRedownload(sharedSpan = false)

    @Test
    fun detailPhysicalRedownloadPreservesReaderChapterSharingItsDelimiterPage() =
        exercisePhysicalRedownload(sharedSpan = true)

    private fun exercisePhysicalRedownload(sharedSpan: Boolean) = runBlocking {
        val external = externalProvider()
        fun body(bytes: ByteArray, pid: String, text: String): ByteArray {
            val page = JSONObject(bytes.decodeToString())
            val posts = page.getJSONObject("Variables").getJSONArray("postlist")
            val index = (0 until posts.length()).single { posts.getJSONObject(it).getString("pid") == pid }
            posts.getJSONObject(index).put("message", "<p>$text</p>")
            return page.toString().encodeToByteArray()
        }
        val physical = external.copy(page1 = body(body(external.page1, "9001", "Original opening"), "9003", "Original continuation"))
        withContext(Dispatchers.Main.immediate) {
            val installed = install(external)
            val book = BookIdentity.Remote(installed.manifest.sourceId.value, "86420")
            val summary = SourceBookSummary(book, "Physical download", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            var input = physical
            var failedPage: String? = null
            var cancelSecond = false
            var offline = false
            val flow = homeController(FixtureTransport { request ->
                val response = transport(input, requests) { check(!offline) }.execute(request)
                val params = query(request.url)
                if (cancelSecond && params["authorid"] == null && params["page"] == "2")
                    throw CancellationException("Cancelled during the second page")
                if (failedPage != null && params["authorid"] == null && params["page"] == failedPage)
                    HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "application/json"), "{}".encodeToByteArray())
                else response
            })
            val credential = SourceGatewayFactory.durableOwner(context, installed)
            val png = ByteArrayOutputStream().use { bytes ->
                val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
                try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) } finally { bitmap.recycle() }
                bytes.toByteArray()
            }
            val repository = CoverRepositoryFactory.create(context, installed.manifest.capabilities.network.origins,
                installed.manifest.capabilities.network.maxResponseBytes, book.sourceId, installed.packageSha256, credential,
                CoverMediaFetcher { _, _ -> check(!offline); CoverMediaPayload(png, "image/png") })
            val media = SourceCoverCacheState(repository, book.sourceId, installed.packageSha256, credential)
            try {
                flow.open(installed); flow.prepareBook(summary); flow.configureCoverRepository(media)
                val result = withSourceNativeReadOperation { flow.requestDirectory(summary) }
                val directory = (result as SourceBookState.Content<SourceDirectory>).value
                assertEquals(SourceDirectoryUnit.PAGE, directory.unit)
                val first = directory.chapters.single { it.chapterId == "thread-86420-page-1" }
                val second = directory.chapters.single { it.chapterId == "thread-86420-page-2" }
                val ids = setOf(first.chapterId, second.chapterId)
                assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(summary, first, directory = directory))
                if (sharedSpan) {
                    // A subsequent fresh opening can contain an author directory while Detail still lists pages.
                    input = external
                    assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(summary, first, redownload = true, directory = directory))
                }
                suspend fun reader(block: suspend (ForumReaderController) -> Unit) {
                    val source = flow.captureForumSource(installed, book)
                    try {
                        val store = flow.forumStore(source, media, summary.canonicalUrl)
                        val engine = ForumReaderController(requireNotNull(store.readInitialLease()), source, store, {})
                        try {
                            engine.loadPhysical(physicalPage = 1, offlineOnly = true)
                            assertNull(engine.state.failure)
                            assertEquals("9006", engine.state.storyBoundary?.endPid)
                            assertEquals(2, engine.state.storyBoundary?.physicalPage)
                            block(engine)
                        } finally { engine.close() }
                    } finally { source.close() }
                }
                lateinit var original: ReaderDocument
                var span: VerifiedForumSpan? = null
                reader { original = requireNotNull(it.state.document) }
                val unchanged = input
                input = input.copy(page1 = body(input.page1, "9001", "Unexpected new opening"))
                val startFill = requests.size
                suspend fun fill() = withSourceReadRefresh { flow.cacheChapter(summary, second, directory = directory) }
                suspend fun checkFirst() {
                    val before = requests.size
                    offline = true
                    try {
                        assertEquals(setOf(first.chapterId), flow.cachedChapterIds(book, ids))
                        reader { assertEquals(original, it.state.document) }
                        assertEquals(before, requests.size)
                    } finally { offline = false }
                }
                failedPage = "2"
                assertEquals(ChapterCacheResult.FAILED, fill())
                checkFirst()
                failedPage = null
                cancelSecond = true
                assertTrue(runCatching { fill() }.exceptionOrNull() is CancellationException)
                checkFirst()
                cancelSecond = false
                assertEquals(ChapterCacheResult.CACHED, fill())
                assertEquals(listOf("2", "2", "2"), requests.drop(startFill).map { query(it.url) }
                    .filter { it["module"] == "viewthread" && it["authorid"] == null }.map { it["page"] })
                input = unchanged
                reader { engine ->
                    assertEquals(original, engine.state.document)
                    if (sharedSpan) {
                        engine.discoverInitialCatalogue()
                        val catalogue = requireNotNull(engine.state.acceptedCatalogue)
                        val entry = catalogue.entries.single { it.candidate.startPid == "9001" }
                        // Discovery alone already depends on page one. No span has been saved yet.
                        // Keep every route and directory link unchanged; only the shared page body differs.
                        input = external.copy(page1 = body(external.page1, "9003", "Changed discovery page"))
                        assertEquals(ChapterCacheResult.FAILED, flow.cacheChapter(summary, first, redownload = true, directory = directory))
                        reader { restored ->
                            restored.restoreCatalogue()
                            assertEquals(catalogue, restored.state.acceptedCatalogue)
                            assertEquals(original, restored.state.document)
                        }
                        input = external
                        engine.cacheOwnerChapter(entry.candidate.entryId)
                        assertEquals(setOf(entry.candidate.entryId), engine.state.cachedOwnerEntries)
                        assertEquals(original, engine.state.document)
                        engine.selectOwner(entry.candidate.entryId, offlineOnly = true)
                        span = (engine.state.unit as ForumReadingUnit.OwnerChapter).span
                        assertEquals(setOf(1, 2), requireNotNull(span).dependencies.map { it.physicalPage }.toSet())
                    }
                }
                suspend fun reopen(expected: List<String>) {
                    val before = requests.size
                    offline = true
                    try {
                        assertEquals(ids, flow.cachedChapterIds(book, ids))
                        reader { engine ->
                            assertEquals(original, engine.state.document)
                            val route = forumEntrySelection(engine.state, second.chapterId)
                            engine.loadPhysical(entryId = route.entryId, offlineOnly = true)
                            assertNull(engine.state.failure)
                            assertEquals(2, (engine.state.unit as ForumReadingUnit.Physical).page)
                            val post = requireNotNull(engine.state.document).blocks.filterIsInstance<ReaderBlock.Post>()
                                .single { it.postId == "9004" }
                            assertEquals(expected, post.blocks.filterIsInstance<ReaderBlock.Paragraph>().map { it.text })
                            span?.let { saved ->
                                engine.restoreCatalogue()
                                engine.selectOwner(saved.entryId, offlineOnly = true)
                                assertNull(engine.state.failure)
                                assertEquals(saved, (engine.state.unit as ForumReadingUnit.OwnerChapter).span)
                            }
                        }
                        assertEquals(before, requests.size)
                        assertNull(library.progress(book))
                        assertTrue(library.readerHistoryEntries().isEmpty())
                        assertTrue(library.completedChapterIds(book).isEmpty())
                    } finally { offline = false }
                }
                suspend fun replace(expected: ChapterCacheResult, fail: String? = null) {
                    failedPage = fail
                    val before = requests.size
                    assertEquals(expected, flow.cacheChapter(summary, second, redownload = true, directory = directory))
                    val reads = requests.drop(before).map { query(it.url) }.filter { it["module"] == "viewthread" }
                    assertEquals(if (fail == "1") listOf("1") else listOf("1", "2"),
                        reads.filter { it["authorid"] == null }.map { it["page"] })
                    assertEquals(if (fail == "1") 0 else 1, reads.count { it["authorid"] == "2468" })
                }
                val old = listOf("Second-page beginning.", "Second-page ending.")
                reopen(old)
                if (!sharedSpan) {
                    // A Reader can finish another page between staging the target and publishing it.
                    val source = flow.captureForumSource(installed, book)
                    try {
                        val store = flow.forumStore(source, media, summary.canonicalUrl)
                        val lease = requireNotNull(store.readInitialLease())
                        val opening = requireNotNull(store.readPage(lease, 1))
                        val page = requireNotNull(store.readPage(lease, 2))
                        val pending = store.replacement(refresh = true, saved = null)
                        val fence = ForumCacheWriteFence(lease, 1, 0, {}, { it() }) { true }
                        val indexKey = ForumCacheCodec.key(lease, "post-index")
                        val records = NormalizedSourceStore(context)
                        val prior = Json.parseToJsonElement(requireNotNull(records.readForumRecord(indexKey)).decodeToString()).jsonObject
                        val onlySecond = JsonObject(prior + ("pages" to JsonObject(prior.getValue("pages").jsonObject - "1")))
                        records.writeForumRecord(indexKey, onlySecond.toString().encodeToByteArray()) { it() }
                        // Stage after loss of the first PID mapping, then let Reader restore it.
                        pending.writePage(lease, page, fence)
                        assertNull(store.readPostPage(lease, "9001"))
                        store.writePage(lease, opening, fence)
                        pending.publishPhysicalReplacement(lease, page.navigation.catalogueEntries.single {
                            it.physicalPage == 2 && it.selectionRole == ForumSelectionRole.CANONICAL
                        }, fence) { }
                        assertEquals(1, store.readPostPage(lease, "9001"))
                        assertEquals(2, store.readPostPage(lease, "9004"))
                    } finally { source.close() }
                }
                val before = requests.size
                assertEquals(ChapterCacheResult.CANCELLED, flow.cacheChapter(summary, second.copy(title = "Foreign row"),
                    redownload = true, directory = directory))
                val retired = runCatching { flow.cacheChapter(summary, second, redownload = true, directory = directory.copy()) }
                assertTrue(retired.exceptionOrNull() is CancellationException || retired.getOrNull() == ChapterCacheResult.CANCELLED)
                assertEquals(before, requests.size)
                if (sharedSpan) {
                    // A shared page is not a blanket veto: identical dependencies can be republished.
                    replace(ChapterCacheResult.CACHED)
                } else {
                    replace(ChapterCacheResult.FAILED, "1")
                    reopen(old)
                    input = physical.copy(page1 = body(physical.page1, "9001", "Unselected candidate"))
                    replace(ChapterCacheResult.FAILED, "2")
                    reopen(old)
                    replace(ChapterCacheResult.FAILED)
                    reopen(old)
                    input = physical
                }
                input = input.copy(page2 = body(input.page2, "9004", "Replacement opening"))
                span?.let { saved ->
                    val records = NormalizedSourceStore(context)
                    for (suffix in listOf("catalogue", "span:${saved.catalogueFingerprint}:${saved.entryId}")) {
                        val key = ForumCacheCodec.key(saved.lease, suffix)
                        val prior = requireNotNull(records.readForumRecord(key))
                        records.writeForumRecord(key, "{".encodeToByteArray()) { it() }
                        try { replace(ChapterCacheResult.FAILED) }
                        finally { records.writeForumRecord(key, prior) { it() } }
                        reopen(old)
                    }
                }
                replace(if (sharedSpan) ChapterCacheResult.FAILED else ChapterCacheResult.CACHED)
                reopen(if (sharedSpan) old else listOf("Replacement opening"))
            } finally { flow.close(); repository.close() }
        }
    }

    @Test
    fun installedProviderReachesSharedReaderCatalogueAdoptionPrivateDownloadAndOfflineResume() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            // Shared fixture reset clears normalized records, not encoded media retained between test runs.
            context.cacheDir.listFiles().orEmpty()
                .filter { it.name.startsWith("cover-") }
                .forEach(File::deleteRecursively)
            context.noBackupFilesDir.listFiles().orEmpty()
                .filter { it.name.startsWith("offline-cover-") }
                .forEach(File::deleteRecursively)
            org.tsuyomi.core.media.api.CoverRepositoryFactory.evictAllMemory()
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            var networkAllowed = true
            var pauseInitialBoundary = true
            val boundaryEntered = CompletableDeferred<Unit>()
            val boundaryRelease = CompletableDeferred<Unit>()
            val transport = transport(input, requests) {
                check(networkAllowed) { "Offline Reader performed an HTTP GET" }
                if (pauseInitialBoundary && query(requests.last().url)["authorid"] != null) {
                    pauseInitialBoundary = false
                    boundaryEntered.complete(Unit)
                    boundaryRelease.await()
                }
            }
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val gateway = SourceGatewayFactory.create(context, pkg, transport, directActionTokens)
                val client = SourceExtensionClient.open(pkg, gateway, nativeReadLease = { operation, book, chapter ->
                    flow.modern.nativeReadLease(pkg, operation, book, chapter)
                })
                ExtensionSourceFlowSession(client, { throw AssertionError("Browser verification is not Reader progress") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg),
                    SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val models = ViewModelStore()
            val lifecycle = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
            val nav = NavHostController(context).apply {
                setLifecycleOwner(lifecycle)
                setViewModelStore(models)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Detail) {
                    composable(Routes.Detail) {}
                    composable(Routes.Reader) {}
                }
            }
            val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
            val preferences = (context.applicationContext as TsuyomiApplication).readerPreferencesRepository
            val previousReplies = preferences.forumReplies(book)
            val summary = SourceBookSummary(book, "Controlled physical thread", author = null, coverUrl = null,
                canonicalUrl = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            var repository: CoverRepository? = null
            try {
                preferences.setForumReplies(book, null)
                val openResult = flow.open(installed)
                assertTrue("Installed source open result=$openResult; activePackage=${flow.operationPackage?.packageSha256}; modernFailure=${flow.modern.failure}",
                    openResult in setOf(SourceSessionOpenResult.OPENED, SourceSessionOpenResult.ALREADY_OPEN, SourceSessionOpenResult.PACKAGE_CHANGED))
                val remotePolicyBefore = requireNotNull(library.sourceRemotePolicy(book.sourceId))
                assertNotNull(installed.sourcePolicy)
                assertEquals(remotePolicyBefore, library.sourceRemotePolicy(book.sourceId))
                flow.prepareBook(summary)
                openForumReader(nav, flow, installed, summary, "thread-86420-page-1")
                assertEquals(Routes.Reader, nav.currentBackStackEntry?.destination?.route)
                val reader = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
                val credential = reader.credentialPartition
                assertEquals("Forum Reader retains the durable source actor, not a live request revision",
                    SourceGatewayFactory.durableOwner(context, installed), credential)
                assertNotEquals("Live credential evidence cannot become the durable Reader/media cache actor",
                    SourceGatewayFactory.legacyMediaCredentialRevision(context, installed), credential)
                val composedCache = SourceCoverCache(context, isPackageTrusted = { it.packageSha256 == installed.packageSha256 })
                try {
                    assertEquals(credential, composedCache.resolve(installed).credentialRevision)
                    assertEquals(credential, composedCache.resolve(installed, credential).credentialRevision)
                } finally { composedCache.clear() }
                val imageBytes = ByteArrayOutputStream().use { bytes ->
                    val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
                    try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) } finally { bitmap.recycle() }
                    bytes.toByteArray()
                }
                var mediaReads = 0
                repository = CoverRepositoryFactory.create(context, installed.manifest.capabilities.network.origins,
                    installed.manifest.capabilities.network.maxResponseBytes, book.sourceId, installed.packageSha256, credential,
                    CoverMediaFetcher { _, _ -> check(networkAllowed); mediaReads++; CoverMediaPayload(imageBytes, "image/png") })
                val media = SourceCoverCacheState(repository, book.sourceId, installed.packageSha256, credential)
                reader.bindMedia(media)
                val starting = async { reader.start(installed) }
                boundaryEntered.await()
                assertNull(reader.state?.document)
                assertEquals(0, mediaReads)
                assertNull(library.progress(book))
                assertTrue(library.readerHistoryEntries().isEmpty())
                boundaryRelease.complete(Unit)
                starting.await()
                val initial = requireNotNull(reader.state)
                assertNull(reader.mountedFailure)
                val initialBodyReads = requests.filter { query(it.url)["module"] == "viewthread" && query(it.url)["authorid"] == null }
                assertEquals(listOf("1"), initialBodyReads.map { query(it.url)["page"] })
                assertTrue(initial.unit is ForumReadingUnit.Physical)
                assertTrue(initial.repliesEnabled)
                assertEquals(setOf("9002"), initial.replyPostIds)
                assertEquals(listOf("9001", "9002", "9003"), initial.document!!.blocks.filterIsInstance<ReaderBlock.Post>().map { it.postId })
                assertTrue(initial.postPresentation.any { !it.signature.isNullOrEmpty() })
                assertEquals(initial.document!!.identity.contentId, initial.navigation!!.canonical(1)!!.contentId)
                assertEquals("9006", initial.storyBoundary?.endPid)
                assertEquals(2, initial.storyBoundary?.physicalPage)
                assertTrue(ForumReaderBinding(initial) {}.navigationTargets().none {
                    it.contentId == forumRepliesContentId(book.remoteBookId)
                })
                val canonicalFirst = initial.navigation!!.canonical(1)!!
                assertEquals(ForumReaderAction.SelectPhysical(canonicalFirst.entryId),
                    forumEntrySelection(initial, canonicalFirst.contentId))
                val unknownEntry = runCatching { forumEntrySelection(initial, "unadmitted-content") }.exceptionOrNull()
                assertTrue(unknownEntry is SourceException)
                assertEquals("entry-target-unknown", (unknownEntry as SourceException).diagnostic.safeCode)
                val direct = initial.navigation!!.catalogueEntries.single { it.postId == "9001" }
                val soleAlias = initial.copy(navigation = initial.navigation!!.copy(catalogueEntries =
                    initial.navigation!!.catalogueEntries.filter { it.contentId != canonicalFirst.contentId || it == direct }))
                assertEquals(ForumReaderAction.SelectPhysical(direct.entryId), forumEntrySelection(soleAlias, canonicalFirst.contentId))
                val aliasOnly = initial.copy(navigation = initial.navigation!!.copy(catalogueEntries =
                    initial.navigation!!.catalogueEntries.map { it.copy(selectionRole = ForumSelectionRole.ALIAS) }))
                val ambiguousEntry = runCatching { forumEntrySelection(aliasOnly, canonicalFirst.contentId) }.exceptionOrNull()
                assertTrue(ambiguousEntry is SourceException)
                assertEquals("entry-target-ambiguous", (ambiguousEntry as SourceException).diagnostic.safeCode)
                assertNull(library.progress(book))
                assertTrue(library.readerHistoryEntries().isEmpty())

                // The separate physical-to-owner adoption flow requires an explicit owner-only origin.
                coroutineScope { reader.dispatch(this, ForumReaderAction.RepliesEnabled(false)) }
                val ownerOnly = requireNotNull(reader.state)
                assertFalse(ownerOnly.repliesEnabled)
                assertEquals(listOf("9001", "9003"), ownerOnly.document!!.blocks.filterIsInstance<ReaderBlock.Post>().map { it.postId })
                exerciseForumNavigationAdoptionAndReplies(reader, flow, nav, installed, summary, media, requests, ownerOnly,
                    mediaReadCount = { mediaReads }, setNetworkAllowed = { networkAllowed = it })
            } finally {
                models.clear()
                repository?.close()
                flow.close()
                preferences.setForumReplies(book, previousReplies)
            }
        }
    }

    @Test
    fun disabled_offline_reader_rejects_credential_replacement_during_final_bookmark_publication() = runBlocking {
        val input = externalProvider()
        val installed = withContext(Dispatchers.Main.immediate) { install(input) }
        assertNotNull("This regression needs the installed protected-source credential partition", installed.sourcePolicy)
        val sourceId = installed.manifest.sourceId.value
        val browser = org.tsuyomi.core.security.VerifiedBrowserSessionStore(context)
        val partition = org.tsuyomi.core.security.SourceCredentialPartition(sourceId, HttpsOrigin("https://bbs.yamibo.com"))
        browser.put(partition, org.tsuyomi.core.security.VerifiedBrowserSession(
            "fixture_session=offline-original", "fixture-webview-agent/1",
            cookieInfo = listOf("fixture_session=offline-original; Domain=bbs.yamibo.com; Path=/; Secure; HttpOnly")))
        val originalRevision = requireNotNull(browser.getSnapshot(partition)).storageRevision
        val identity = BookIdentity.Remote(sourceId, "86420")
        val summary = SourceBookSummary(identity, "Credential-partitioned offline Reader", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
        val chapters = listOf(
            SourceChapter("offline-owner-1", "Retained first chapter", summary.canonicalUrl),
            SourceChapter("offline-owner-2", "Retained bookmarked chapter", summary.canonicalUrl),
        )
        val documents = chapters.map { chapter -> ReaderDocument(DocumentIdentity(identity, chapter.chapterId), chapter.title,
            listOf(ReaderBlock.Paragraph("p-${chapter.chapterId}", "Retained credential-partitioned chapter text"))) }
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        var openedSessions = 0
        val flow = withContext(Dispatchers.Main.immediate) {
            controller { pkg ->
                openedSessions++
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, FixtureTransport { request ->
                    requests += request
                    throw AssertionError("Disabled offline Reader must not issue a source request")
                }, directActionTokens))
                ExtensionSourceFlowSession(client, { throw AssertionError("Offline Reader must not open verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }.also { it.open(installed); it.prepareBook(summary); it.prepareChapter(chapters.first()) }
        }
        val mainHeld = java.util.concurrent.CountDownLatch(1)
        val releaseMain = java.util.concurrent.CountDownLatch(1)
        val bookmarkEntered = CompletableDeferred<Unit>()
        val paused = java.util.concurrent.atomic.AtomicBoolean()
        var owner: SourceReaderRouteOwner? = null
        val readerState = SavedStateHandle()
        try {
            val authority = withContext(Dispatchers.Main.immediate) {
                requireNotNull(flow.modern.normalizedAuthority(ActiveSourceSession(installed, flow.mediaOwnerGeneration)))
            }
            withContext(Dispatchers.IO) {
                val store = NormalizedSourceStore(context)
                store.writeDirectory(SourceDirectory(identity, chapters), authority)
                documents.forEach { store.writeDocument(identity, it, authority) }
                library.setSourceEnabled(sourceId, false)
            }
            val bookmark = withContext(Dispatchers.Main.immediate) {
                flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                val reader = SourceReaderRouteOwner(flow, readerState).also { owner = it }
                reader.load(offlineOnly = true)
                assertEquals("A disabled source must still read its matching local credential partition", documents.first(), reader.document)
                ReaderLocator(documents.last().identity, chapterProgress = 0.0, capturedAt = SOURCE_FLOW_TEST_TIME)
                    .also { assertTrue(flow.toggleBookmark(it)) }
            }
            queryObserver = { sql ->
                if (sql.startsWith("SELECT", ignoreCase = true) && sql.contains("FROM reader_bookmarks", ignoreCase = true) &&
                    paused.compareAndSet(false, true)) {
                    // The cached chapter has passed its real offline partition admission. Let the
                    // bookmark transaction finish while holding only its final Main continuation.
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
                    withContext(Dispatchers.IO) {
                        browser.put(partition, org.tsuyomi.core.security.VerifiedBrowserSession(
                            "fixture_session=offline-replacement", "fixture-webview-agent/1",
                            cookieInfo = listOf("fixture_session=offline-replacement; Domain=bbs.yamibo.com; Path=/; Secure; HttpOnly")))
                        assertNotEquals(originalRevision, requireNotNull(browser.getSnapshot(partition)).storageRevision)
                    }
                    releaseMain.countDown()
                    withTimeout(30_000) { selecting.await() }
                    withContext(Dispatchers.Main.immediate) {
                        val reader = requireNotNull(owner)
                        assertEquals("Credential persistence must not reopen the captured session", 1, openedSessions)
                        assertNull("A pending offline load from the previous credential partition must not mount after bookmark IO", reader.document)
                        assertNull(reader.restoredLocator)
                        assertFalse(reader.loading)
                        assertEquals("Retired offline publication must preserve the user's pending bookmark", bookmark.bookmarkPositionKey(),
                            readerState.get<String>("reader-pending-bookmark-position"))
                        assertNotNull("A still-current rejected offline read must expose Retry/cache recovery", reader.failure)
                    }
                    assertFalse(requireNotNull(library.sourceRemotePolicy(sourceId)).sourceEnabled)
                    assertTrue(requests.isEmpty())
                    assertNull(library.progress(identity))
                    assertTrue(library.readerHistoryEntries().isEmpty())
                    assertEquals(listOf(bookmark), library.bookmarks(identity))
                } finally {
                    releaseMain.countDown()
                    selecting.cancel()
                    selecting.join()
                }
            }
        } finally {
            releaseMain.countDown()
            queryObserver = null
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) { owner?.dispose(); flow.close() }
        }
    }

    private suspend fun exerciseForumNavigationAdoptionAndReplies(
        reader: ForumReaderRouteOwner,
        flow: SourceFlowController,
        nav: NavHostController,
        installed: VerifiedHxpPackage,
        summary: SourceBookSummary,
        media: SourceCoverCacheState,
        requests: CopyOnWriteArrayList<HostHttpRequest>,
        initial: ForumReaderState,
        mediaReadCount: () -> Int,
        setNetworkAllowed: (Boolean) -> Unit,
    ) {
        val book = summary.identity
        suspend fun action(value: ForumReaderAction) = coroutineScope { reader.dispatch(this, value) }
        suspend fun observe(postId: String, at: Instant, offset: Int = 0): ReaderLocator {
            val state = requireNotNull(reader.state)
            val document = requireNotNull(state.document)
            val index = document.blocks.indexOfFirst { (it as? ReaderBlock.Post)?.postId == postId }
            assertTrue(index >= 0)
            val session = ReaderDocumentSession(document, state.locator, ReaderPresentation.SCROLL)
            session.navigateToBlock(index, offset)
            val locator = session.capture(at)
            assertEquals(postId, locator.blockId)
            assertEquals("post-$postId", document.blocks[index].blockId)
            action(ForumReaderAction.ObservedLocator(state.documentGeneration, document, locator, LocatorPrecision.EXACT))
            return locator
        }
        val origin = observe("9001", Instant.parse("2026-10-12T00:00:00Z"))
        assertTrue(reader.saveProgress(origin, LocatorPrecision.EXACT, initial.documentGeneration))
        val progressBeforeJump = library.progress(book)
        val decoration = origin.copy(textAnchorDigest = null, characterOffset = null,
            capturedAt = origin.capturedAt.plusMillis(100))
        action(ForumReaderAction.ObservedLocator(initial.documentGeneration, initial.document!!, decoration, LocatorPrecision.DEGRADED))
        assertFalse(reader.saveProgress(decoration, LocatorPrecision.DEGRADED, initial.documentGeneration))
        assertEquals(progressBeforeJump, library.progress(book))
        val alias = initial.navigation!!.catalogueEntries.single { it.postId == "9001" }
        val jumpStart = requests.size
        action(ForumReaderAction.SelectPhysical(alias.entryId))
        assertNull(reader.state?.failure)
        assertEquals(alias.entryId, (reader.state!!.unit as ForumReadingUnit.Physical).selectedEntryId)
        assertEquals("9001", reader.state?.locator?.blockId)
        assertEquals(jumpStart, requests.size)
        assertEquals(progressBeforeJump, library.progress(book))
        val nextPageStart = requests.size
        action(ForumReaderAction.Adjacent(forward = true))
        assertNull(reader.state?.failure)
        val secondPage = requireNotNull(reader.state)
        assertEquals(2, (secondPage.unit as ForumReadingUnit.Physical).page)
        assertEquals(listOf("9004", "9006"), secondPage.document!!.blocks.filterIsInstance<ReaderBlock.Post>().map { it.postId })
        assertEquals(initial.navigation!!.revision, secondPage.navigation!!.revision)
        assertEquals(1, requests.size - nextPageStart)
        assertEquals("2", query(requests[nextPageStart].url)["page"])
        val secondPageLocator = observe("9004", Instant.parse("2026-10-12T00:00:00.250Z"))
        assertEquals("9004", secondPageLocator.blockId)
        assertEquals(progressBeforeJump, library.progress(book))
        val completed = requireNotNull(secondPage.document).identity.contentId
        val completion = SourceGatewayFactory.withSourcePublication(context) {
            withContext(Dispatchers.Main.immediate) {
                val pending = requireNotNull(reader.submitCompletion(completed, secondPage.documentGeneration))
                action(ForumReaderAction.Adjacent(forward = false))
                assertEquals(1, (reader.state!!.unit as ForumReadingUnit.Physical).page)
                pending
            }
        }
        withTimeout(10_000) { completion.join() }
        assertEquals(setOf(completed), library.completedChapterIds(book))
        assertNull(reader.state?.failure)
        assertEquals(1, (reader.state!!.unit as ForumReadingUnit.Physical).page)
        assertEquals(initial.navigation!!.revision, reader.state!!.navigation!!.revision)
        observe("9001", Instant.parse("2026-10-12T00:00:00.500Z"))
        val generationBeforeCatalogue = reader.state!!.documentGeneration
        val progressBeforeCatalogue = library.progress(book)
        val historyBeforeCatalogue = library.readerHistoryEntries()
        val catalogueReads = requests.size
        action(ForumReaderAction.RebuildCatalogue)
        val accepted = requireNotNull(reader.state?.acceptedCatalogue) { reader.state?.failure.toString() }
        assertEquals(listOf("9001", "9004"), accepted.entries.map { it.candidate.startPid })
        assertEquals("Metadata catalogue construction reads only discovery page 1", listOf("1"), requests.drop(catalogueReads)
            .filter { query(it.url)["module"] == "viewthread" && query(it.url)["authorid"] == null }.map { query(it.url)["page"] })
        assertTrue(accepted.entries.all { it.physicalPage == null && it.contentId == null && it.postIndex == null })
        assertEquals(listOf(1), accepted.dependencies.map { it.physicalPage })
        assertEquals(generationBeforeCatalogue, reader.state!!.documentGeneration)
        assertEquals(progressBeforeCatalogue, library.progress(book))
        assertEquals(historyBeforeCatalogue, library.readerHistoryEntries())

        val physicalDirectoryState = requireNotNull(reader.state)
        assertTrue(physicalDirectoryState.unit is ForumReadingUnit.Physical)
        val ownerEntry = accepted.entries.first().candidate.entryId
        val ownerRow = ForumReaderBinding(physicalDirectoryState) {}.navigationTargets()
            .single { it.contentId == forumOwnerContentId(ownerEntry) }
        val directoryActions = mutableListOf<ForumReaderAction>()
        coroutineScope {
            ForumReaderBinding(physicalDirectoryState) { selected ->
                directoryActions += selected
                reader.dispatch(this, selected)
            }.select(ownerRow)
        }
        assertEquals(listOf(ForumReaderAction.SelectOwner(ownerEntry)), directoryActions)
        assertNull(reader.state?.failure)
        val explicitOwnerState = requireNotNull(reader.state)
        assertEquals(ownerEntry, (explicitOwnerState.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertNull(explicitOwnerState.adoptionOffer)
        assertEquals(progressBeforeCatalogue, library.progress(book))
        assertEquals(historyBeforeCatalogue, library.readerHistoryEntries())
        action(ForumReaderAction.CatalogueEnabled(false))
        val physicalMode = requireNotNull(reader.state)
        assertFalse(physicalMode.catalogueEnabled)
        val physicalEntry = requireNotNull(physicalDirectoryState.navigation!!.canonical(1)).entryId
        val physicalRow = ForumReaderBinding(physicalMode) {}.navigationTargets()
            .single { it.contentId == physicalEntry }
        directoryActions.clear()
        coroutineScope {
            ForumReaderBinding(physicalMode) { selected ->
                directoryActions += selected
                reader.dispatch(this, selected)
            }.select(physicalRow)
        }
        assertEquals(listOf(ForumReaderAction.SelectPhysical(physicalEntry)), directoryActions)
        assertNull(reader.state?.failure)
        assertEquals(1, (reader.state!!.unit as ForumReadingUnit.Physical).page)
        assertNull(reader.state!!.adoptionOffer)
        assertEquals(progressBeforeCatalogue, library.progress(book))
        assertEquals(historyBeforeCatalogue, library.readerHistoryEntries())
        observe("9001", Instant.parse("2026-10-12T00:00:00.750Z"))
        action(ForumReaderAction.CatalogueEnabled(true))

        action(ForumReaderAction.OfferAdoption)
        val offer = requireNotNull(reader.state?.adoptionOffer) { reader.state?.failure.toString() }
        action(ForumReaderAction.ConfirmAdoption(offer))
        val adopted = requireNotNull(reader.state)
        val ownerUnit = adopted.unit as ForumReadingUnit.OwnerChapter
        assertTrue(adopted.documentGeneration > initial.documentGeneration)
        assertEquals(listOf("9001", "9003"), ownerUnit.span.orderedOwnerPids)
        assertEquals(progressBeforeCatalogue, library.progress(book))
        val adoptedLocator = observe("9001", Instant.parse("2026-10-12T00:00:01Z"))
        assertTrue(reader.saveProgress(adoptedLocator, LocatorPrecision.EXACT, adopted.documentGeneration))
        val progressBeforeDownload = library.progress(book)
        action(ForumReaderAction.CacheOwnerChapter(ownerUnit.entryId))
        assertNull(reader.state?.failure)
        assertTrue(ownerUnit.entryId in reader.state!!.cachedOwnerEntries)
        assertTrue(mediaReadCount() > 0)
        assertEquals(adopted.documentGeneration, reader.state!!.documentGeneration)
        assertEquals(progressBeforeDownload, library.progress(book))

        val beforeSwitch = requests.size
        assertFalse(adopted.showReplies)
        action(ForumReaderAction.RepliesEnabled(true))
        assertTrue(reader.state!!.showReplies)
        assertEquals(setOf("9002"), reader.state!!.replyPostIds)
        assertNull(reader.state?.failure)
        assertEquals("9001", reader.state!!.locator?.blockId)
        assertEquals(listOf("9001", "9003", "9002"), reader.state!!.document!!.blocks.filterIsInstance<ReaderBlock.Post>().map { it.postId })
        assertNull(reader.state?.adoptionOffer)
        action(ForumReaderAction.OfferAdoption)
        val replyPosition = observe("9002", Instant.parse("2026-10-12T00:00:01.500Z"), offset = 2)
        val replyGeneration = reader.state!!.documentGeneration
        // Block the same publication lock as Room, without pre-saving the observed reply.
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val blocker = async {
                SourceGatewayFactory.withSourcePublication(context) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            try {
                withTimeout(10_000) { entered.await() }
                reader.dispatch(this, ForumReaderAction.RepliesEnabled(false))
                assertEquals(replyGeneration, reader.state!!.documentGeneration)
                assertTrue(reader.state!!.showReplies)
                reader.dispatch(this, ForumReaderAction.Cancel)
                assertEquals(progressBeforeDownload, library.progress(book))
                reader.dispatch(this, ForumReaderAction.RepliesEnabled(false))
                assertTrue(reader.state!!.showReplies)
            } finally {
                release.complete(Unit)
                blocker.await()
            }
        }
        val replyProgress = requireNotNull(library.progress(book))
        assertEquals(replyPosition, replyProgress.locator)
        assertFalse(reader.saveProgress(replyPosition, LocatorPrecision.EXACT, replyGeneration))
        val hidden = requireNotNull(reader.state)
        assertFalse(hidden.showReplies)
        assertEquals(ownerUnit, hidden.unit)
        assertEquals(replyPosition, hidden.hiddenReply)
        assertEquals(ownerUnit.span.document, hidden.document)
        assertTrue(hidden.replyPostIds.isEmpty())
        assertTrue(hidden.postPresentation.none { it.postId == "9002" })
        val parked = observe("9003", Instant.parse("2026-10-12T00:00:01.550Z"))
        assertFalse(reader.saveProgress(parked, LocatorPrecision.EXACT, hidden.documentGeneration))
        assertNull(reader.completionTarget(hidden.document!!.identity.contentId, hidden.documentGeneration))
        assertFalse(reader.flushMountedObservation())
        assertEquals(replyProgress, library.progress(book))
        assertEquals(beforeSwitch, requests.size)
        openForumReader(nav, flow, installed, summary)
        val replyContinue = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
        replyContinue.bindMedia(media)
        replyContinue.start(installed)
        assertNull(replyContinue.mountedFailure)
        assertNull(replyContinue.state?.failure)
        assertEquals(ownerUnit, replyContinue.state?.unit)
        assertFalse(replyContinue.state!!.showReplies)
        assertEquals(replyPosition.blockId, replyContinue.state?.hiddenReply?.blockId)
        assertEquals(replyPosition.characterOffset, replyContinue.state?.hiddenReply?.characterOffset)
        coroutineScope { replyContinue.dispatch(this, ForumReaderAction.RepliesEnabled(true)) }
        assertTrue(replyContinue.state!!.showReplies)
        assertEquals(ownerUnit, replyContinue.state?.unit)
        assertEquals("9002", replyContinue.state!!.locator?.blockId)
        assertEquals(replyPosition.characterOffset, replyContinue.state!!.locator?.characterOffset)
        assertEquals(replyProgress, library.progress(book))
        replyContinue.release()
        assertTrue(nav.popBackStack())
        action(ForumReaderAction.RepliesEnabled(true))
        assertEquals(replyPosition.blockId, reader.state?.locator?.blockId)
        assertEquals(replyPosition.characterOffset, reader.state?.locator?.characterOffset)
        observe("9001", Instant.parse("2026-10-12T00:00:01.600Z"))
        assertNull(reader.state?.adoptionOffer)
        action(ForumReaderAction.RepliesEnabled(false))
        assertNull(reader.state?.failure)
        assertEquals("9001", reader.state!!.locator?.blockId)
        action(ForumReaderAction.SelectOwner(ownerUnit.entryId))
        val finalPosition = observe("9003", Instant.parse("2026-10-12T00:00:02Z"))
        assertTrue(reader.saveProgress(finalPosition, LocatorPrecision.EXACT, reader.state!!.documentGeneration))
        coroutineScope { reader.retry(this, installed, offline = true) }
        assertNull(reader.state?.failure)
        exerciseForumOfflineResumeAndRetirement(reader, flow, nav, installed, summary, media, requests, initial,
            origin, secondPage, secondPageLocator, finalPosition, mediaReadCount, setNetworkAllowed)
    }

    private suspend fun exerciseForumOfflineResumeAndRetirement(
        reader: ForumReaderRouteOwner,
        flow: SourceFlowController,
        nav: NavHostController,
        installed: VerifiedHxpPackage,
        summary: SourceBookSummary,
        media: SourceCoverCacheState,
        requests: CopyOnWriteArrayList<HostHttpRequest>,
        initial: ForumReaderState,
        origin: ReaderLocator,
        secondPage: ForumReaderState,
        secondPageLocator: ReaderLocator,
        finalPosition: ReaderLocator,
        mediaReadCount: () -> Int,
        setNetworkAllowed: (Boolean) -> Unit,
    ) {
        val book = summary.identity
        val savedState = nav.currentBackStackEntry!!.savedStateHandle
        val savedProgress = library.progress(book)
        val getCount = requests.size
        val mediaCount = mediaReadCount()
        reader.release()
        setNetworkAllowed(false)
        library.setSourceEnabled(book.sourceId, false)
        flow.sourceOptionsChanged(book.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
        var restored = ForumReaderRouteOwner(flow, savedState)
        restored.bindMedia(media)
        restored.start(installed) // Restores the user's persisted offline-only mode, not a test bypass.
        assertNull(restored.mountedFailure)
        assertNull(restored.state?.failure)
        assertTrue(restored.state?.unit is ForumReadingUnit.OwnerChapter)
        assertFalse(restored.state!!.showReplies)
        assertTrue(restored.state!!.replyPostIds.isEmpty())
        assertEquals(finalPosition.blockId, restored.state?.locator?.blockId)
        assertEquals(getCount, requests.size)
        assertEquals(mediaCount, mediaReadCount())
        assertEquals(savedProgress, library.progress(book))
        val image = restored.state!!.document!!.blocks.asSequence().flatMap { it.nestedBlocks() }
            .filterIsInstance<ReaderBlock.Image>().first()
        coroutineScope { restored.loadImage(image, media, this) }
        assertTrue(restored.imageStates[image.blockId] is CoverUiState.Ready)
        assertFalse(requireNotNull(library.sourceRemotePolicy(book.sourceId)).sourceEnabled)
        assertEquals(getCount, requests.size)
        library.setSourceEnabled(book.sourceId, true)
        flow.sourceOptionsChanged(book.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
        assertEquals("Re-enabling a retained offline forum owner must not issue a request", getCount, requests.size)
        assertEquals(mediaCount, mediaReadCount())
        restored.release()
        val historyBeforeEntry = library.readerHistoryEntries()
        openForumReader(nav, flow, installed, summary, "unadmitted-content")
        val rejectedEntry = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
        rejectedEntry.bindMedia(media)
        rejectedEntry.start(installed, offline = true)
        assertEquals("entry-target-unknown", rejectedEntry.mountedFailure?.diagnostic?.safeCode)
        assertNull(rejectedEntry.state?.document)
        assertFalse(rejectedEntry.saveProgress(finalPosition, LocatorPrecision.EXACT, 0L))
        assertEquals(savedProgress, library.progress(book))
        assertEquals(historyBeforeEntry, library.readerHistoryEntries())
        assertEquals(getCount, requests.size)
        rejectedEntry.release()
        assertTrue(nav.popBackStack())
        val requestedPhysical = secondPage.navigation!!.canonical(2)!!
        openForumReader(nav, flow, installed, summary, requestedPhysical.contentId)
        val selectedEntry = requireNotNull(nav.currentBackStackEntry)
        val explicitlySelected = forumReaderRouteOwner(selectedEntry, flow)
        explicitlySelected.bindMedia(media)
        explicitlySelected.start(installed, offline = true)
        assertNull(explicitlySelected.mountedFailure)
        assertEquals(ForumReadingUnit.Physical(2, requestedPhysical.entryId), explicitlySelected.state?.unit)
        assertEquals(book, explicitlySelected.state?.document?.identity?.book)
        assertEquals(savedProgress, library.progress(book))
        assertEquals(getCount, requests.size)
        coroutineScope { explicitlySelected.dispatch(this, ForumReaderAction.Adjacent(forward = false)) }
        assertEquals(1, (explicitlySelected.state!!.unit as ForumReadingUnit.Physical).page)
        explicitlySelected.release()
        // The explicit target is one-shot: re-entry uses the actual saved owner/PID progress.
        restored = ForumReaderRouteOwner(flow, selectedEntry.savedStateHandle)
        restored.bindMedia(media)
        restored.start(installed)
        assertNull(restored.mountedFailure)
        assertTrue(restored.state?.unit is ForumReadingUnit.OwnerChapter)
        assertEquals(finalPosition.blockId, restored.state?.locator?.blockId)
        assertEquals(savedProgress, library.progress(book))
        assertEquals(getCount, requests.size)
        val resumeLease = requireNotNull(restored.state).lease
        restored.release()
        val physicalIntent = secondPageLocator.copy(capturedAt = finalPosition.capturedAt.plusSeconds(1))
        assertEquals(org.tsuyomi.shared.librarydomain.ProgressWriteResult.APPLIED,
            library.saveProgress(org.tsuyomi.shared.librarydomain.ReadingProgress(book, physicalIntent)))
        // Detail can hand off its selection before hydration. Its old in-memory owner position
        // must not override this newer physical owner PID or suppress the default discussion.
        (context.applicationContext as TsuyomiApplication).readerPreferencesRepository.setForumReplies(book, null)
        flow.beginDetailSelection(summary)
        assertNotEquals(physicalIntent, flow.selectedReadingProgress?.locator)
        val physicalProgress = library.progress(book)
        val historyBeforeMissingResume = library.readerHistoryEntries()
        val pageKey = ForumCacheCodec.key(resumeLease, "page:2")
        assertTrue(File(context.noBackupFilesDir, "normalized-source-content/forum/$pageKey.json").delete())
        openForumReader(nav, flow, installed, summary)
        restored = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
        restored.bindMedia(media)
        restored.start(installed, offline = true)
        assertEquals(ForumFailureKind.OFFLINE_MISSING, restored.state?.failure?.kind)
        assertNull(restored.state?.document)
        coroutineScope { restored.dispatch(this, ForumReaderAction.ObservedLocator(initial.documentGeneration, initial.document!!, origin, LocatorPrecision.EXACT)) }
        assertFalse(restored.saveProgress(origin, LocatorPrecision.EXACT, initial.documentGeneration))
        assertEquals(physicalProgress, library.progress(book))
        assertEquals(historyBeforeMissingResume, library.readerHistoryEntries())
        assertEquals(getCount, requests.size)
        setNetworkAllowed(true)
        val retryStart = requests.size
        coroutineScope { restored.retry(this, installed, offline = false) }
        assertNull(restored.mountedFailure)
        assertNull(restored.state?.failure)
        assertEquals(2, (restored.state!!.unit as ForumReadingUnit.Physical).page)
        assertEquals(physicalIntent.blockId, restored.state!!.locator?.blockId)
        assertEquals(physicalIntent.characterOffset, restored.state!!.locator?.characterOffset)
        assertTrue(restored.state!!.repliesEnabled)
        assertEquals(setOf("9005"), restored.state!!.replyPostIds)
        assertEquals(listOf("9004", "9005", "9006"), restored.state!!.document!!.blocks.filterIsInstance<ReaderBlock.Post>().map { it.postId })
        assertEquals(listOf("2"), requests.drop(retryStart).filter {
            query(it.url)["module"] == "viewthread" && query(it.url)["authorid"] == null
        }.map { query(it.url)["page"] })
        assertEquals(physicalProgress, library.progress(book))
        assertEquals(historyBeforeMissingResume, library.readerHistoryEntries())
        restored.release()
        // Explicit semantic Continue attempts the saved tail directly; missing offline evidence preserves progress.
        val tailIntent = physicalIntent.copy(document = physicalIntent.document.copy(contentId = forumRepliesContentId(book.remoteBookId)),
            capturedAt = physicalIntent.capturedAt.plusSeconds(1))
        assertEquals(org.tsuyomi.shared.librarydomain.ProgressWriteResult.APPLIED,
            library.saveProgress(org.tsuyomi.shared.librarydomain.ReadingProgress(book, tailIntent)))
        flow.prepareBook(summary)
        val tailProgress = library.progress(book)
        val historyBeforeTailEntry = library.readerHistoryEntries()
        val beforeTailEntry = requests.size
        openForumReader(nav, flow, installed, summary)
        val pendingTail = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
        pendingTail.bindMedia(media)
        pendingTail.start(installed, offline = true)
        assertNotNull(pendingTail.mountedFailure ?: pendingTail.state?.failure?.sourceFailure)
        assertNull(pendingTail.state?.document)
        assertEquals(beforeTailEntry, requests.size)
        assertEquals(tailProgress, library.progress(book))
        assertEquals(historyBeforeTailEntry, library.readerHistoryEntries())
        assertTrue(nav.popBackStack())
        // Restore the admitted physical intent for the existing source-retirement assertion.
        val admittedPhysical = physicalIntent.copy(capturedAt = tailIntent.capturedAt.plusSeconds(1))
        library.saveProgress(org.tsuyomi.shared.librarydomain.ReadingProgress(book, admittedPhysical))
        flow.prepareBook(summary)
        restored = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
        restored.bindMedia(media)
        restored.start(installed, offline = true)
        val pendingGeneration = restored.state!!.documentGeneration
        flow.prepareBook(summary.copy(identity = BookIdentity.Remote(book.sourceId, "86421")))
        restored.invalidateIfRetired(installed)
        assertNull(restored.state)
        assertTrue(restored.isRetired)
        assertFalse(restored.saveProgress(finalPosition, LocatorPrecision.EXACT, pendingGeneration))
        restored.release()

    }

    /** Injects SDK failures at real boundary handoff admission, not general authority or byte counters. */
    @Test
    fun installedBoundarySdkFailuresStayTypedAndRetryFreshDiscovery() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
            val summary = SourceBookSummary(book, "Boundary retry thread", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
                val requests = CopyOnWriteArrayList<HostHttpRequest>()
                val nextBoundaryFailure = AtomicReference<SourceFailureCodeV1?>()
                val nextAdmissionFailure = AtomicReference<SourceFailureCodeV1?>()
                val boundaryFaultAttempts = java.util.concurrent.atomic.AtomicInteger()
                val physical = transport(input, requests) {}
                val boundaryTransport = object : HostHttpTransport by physical, HostNativeSingleHandoffTransport {
                    override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
                        if (query(request.url)["authorid"] != null) {
                            nextBoundaryFailure.getAndSet(null)?.let { code ->
                                // The delegate invokes the genuine prepared request's admission before accepting it.
                                nextAdmissionFailure.set(code)
                                boundaryFaultAttempts.incrementAndGet()
                            }
                        }
                        return physical.executeSingleHandoff(request)
                    }
                }
                lateinit var flow: SourceFlowController
                lateinit var sdk: SourceExtensionClient
                flow = controller { pkg ->
                    val gateway = SourceGatewayFactory.create(context, pkg, boundaryTransport, directActionTokens,
                        cache = InMemoryHostNetworkCache())
                    sdk = SourceExtensionClient.open(pkg, gateway, nativeReadLease = { operation, identity, chapter ->
                        flow.modern.nativeReadLease(pkg, operation, identity, chapter)
                    })
                    ExtensionSourceFlowSession(sdk, { throw AssertionError("Boundary reading cannot open verification") },
                        SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
                }
                var captured: InstalledForumReaderSource? = null
                var adapter: InstalledForumReaderSource? = null
                var engine: ForumReaderController? = null
                try {
                    flow.open(installed)
                    flow.prepareBook(summary)
                    val guard = flow.captureForumSource(installed, book).also { captured = it }
                    val initialOperation = guard.captureOperation()
                    val initial = guard.load(ForumPageTarget.PhysicalPage(1), false, guard.limits.deadlineMillis, initialOperation)
                    val lease = guard.lease(initial)
                    val readLease = flow.modern.sourceReadLease(installed) {
                        nextAdmissionFailure.getAndSet(null)?.let { throw SourceProjectionException(it) }
                    }
                    val source = InstalledForumReaderSource(installed, book, sdk, readLease, guard.credentialPartition,
                        current = guard::isCurrent,
                        atomicCommit = { action ->
                            initialOperation.publish(action)
                            true
                        },
                        captureReadAuthority = { ForumReadAuthority(readLease, commit = initialOperation::commit) }).also { adapter = it }
                    val media = SourceCoverCacheState(null, book.sourceId, installed.packageSha256, guard.credentialPartition)
                    val store = flow.forumStore(guard, media, summary.canonicalUrl)
                    val published = mutableListOf<ForumReaderState>()
                    val reader = ForumReaderController(lease, source, store, published::add).also { engine = it }
                    for (code in listOf(SourceFailureCodeV1.CAPPED, SourceFailureCodeV1.INCOMPLETE)) {
                        val attemptsBefore = boundaryFaultAttempts.get()
                        nextBoundaryFailure.set(code)
                        reader.loadInitial(initial, source.captureOperation())
                        assertEquals("The bounded boundary handoff must reach the fault exactly once", attemptsBefore + 1, boundaryFaultAttempts.get())
                        assertNull(nextBoundaryFailure.get())
                        assertNull(nextAdmissionFailure.get())
                        val expected = if (code == SourceFailureCodeV1.CAPPED) ForumFailureKind.CAPPED else ForumFailureKind.INCOMPLETE
                        assertEquals(expected, reader.state.failure?.kind)
                        assertNull(reader.state.document)
                        assertNull(reader.state.storyBoundary)
                        assertTrue(published.all { it.document == null })
                        assertTrue(requests.none { query(it.url)["authorid"] != null })
                        assertNull(library.progress(book))
                        assertTrue(library.readerHistoryEntries().isEmpty())
                    }
                    val beforeRetry = requests.size
                    reader.loadPhysical(physicalPage = 2)
                    assertNull(reader.state.failure)
                    assertNotNull(reader.state.storyBoundary)
                    assertEquals(2, (reader.state.unit as ForumReadingUnit.Physical).page)
                    assertEquals(book, reader.state.document?.identity?.book)
                    assertTrue(requests.drop(beforeRetry).any { query(it.url)["authorid"] != null })
                    assertEquals(listOf("2"), requests.drop(beforeRetry).filter {
                        query(it.url)["module"] == "viewthread" && query(it.url)["authorid"] == null
                    }.map { query(it.url)["page"] })
                    assertNull(library.progress(book))
                    assertTrue(library.readerHistoryEntries().isEmpty())
                } finally {
                    engine?.close()
                    adapter?.close()
                    captured?.close()
                    flow.close()
                }
        }
    }

    @Test
    fun cachedStorySpanRebindsCompatiblePackageAndOnlyTransfersMatchingCatalogueAndOwner() =
        exerciseAdmittedAuthorChapter { flow, reader ->
            val state = requireNotNull(reader.state)
            val catalogue = requireNotNull(state.acceptedCatalogue)
            val boundary = requireNotNull(state.storyBoundary)
            val span = (state.unit as ForumReadingUnit.OwnerChapter).span
            val current = catalogue.lease
            val old = current.copy(packageRevision = SourceSearchStore.digest("prior-package"), grantRevision = "prior-grant")
            val records = NormalizedSourceStore(context)
            val source = flow.captureForumSource(requireNotNull(flow.operationPackage), current.book)
            try {
                val store = flow.forumStore(source, null, reader.summary.canonicalUrl)
                val oldBoundary = boundary.copy(lease = old)
                val oldSpan = span.copy(lease = old)
                val suffix = "span:${catalogue.fingerprint}:${span.entryId}"
                suspend fun save(suffix: String, value: JsonObject) = records.writeForumRecord(
                    ForumCacheCodec.key(old, suffix), value.toString().encodeToByteArray()) { it() }
                fun transfer(label: String): ForumSourceLease {
                    val owner = SourceSearchStore.digest(label)
                    records.transferSignerOwner(old.book.sourceId, old.packageRevision, old.grantRevision, old.credentialRevision, owner)
                    return old.copy(credentialRevision = owner,
                        sourceFingerprint = SourceSearchStore.digest("${old.book.sourceId}\u0000$owner"))
                }
                save("catalogue", ForumCacheCodec.catalogue(catalogue.copy(lease = old)))
                save("story-boundary", ForumCacheCodec.boundary(oldBoundary))
                save(suffix, ForumCacheCodec.span(oldSpan))
                assertFalse(source.isCurrent(old))
                assertEquals(boundary, store.readBoundary(current))
                val count = catalogue.entries.size
                val endPid = span.orderedOwnerPids.last()
                val index = catalogue.chronologicalEntries.indexOfFirst { it.candidate.entryId == span.entryId }
                if (span.endPidExclusive != null) {
                    assertNull(store.findStorySpan(catalogue, endPid, index + 1))
                    save(suffix, ForumCacheCodec.span(oldSpan.copy(endPidExclusive = null)))
                }
                assertEquals(ForumStorySpan(index, span.dependencies), store.findStorySpan(catalogue, endPid, count))
                assertNull(store.findStorySpan(catalogue, "not-the-end", count))
                assertNull(store.findStorySpan(catalogue, endPid, index))
                if (span.endPidExclusive != null) save(suffix, ForumCacheCodec.span(oldSpan))
                assertEquals(span, store.readSpan(current, catalogue.fingerprint, span.entryId))
                assertNull(store.findStorySpan(catalogue.copy(fingerprint = "0".repeat(64)), endPid, count))

                val moved = transfer("approved-predecessor-owner")
                fun read(suffix: String) = Json.parseToJsonElement(requireNotNull(
                    records.readForumRecord(ForumCacheCodec.key(moved, suffix))).decodeToString()).jsonObject
                val rebound = ForumCacheCodec.decodeCatalogue(read("catalogue"), moved)
                assertNotEquals(catalogue.fingerprint, rebound.fingerprint)
                assertEquals(forumCatalogueFingerprint(moved, rebound.entries, rebound.dependencies), rebound.fingerprint)
                val movedSuffix = "span:${rebound.fingerprint}:${span.entryId}"
                assertEquals(span.copy(lease = moved, catalogueFingerprint = rebound.fingerprint),
                    ForumCacheCodec.decodeSpan(read(movedSuffix), moved))
                assertEquals(boundary.copy(lease = moved), ForumCacheCodec.decodeBoundary(read("story-boundary"), moved))

                // A matching key never authorizes bytes from another owner or catalogue.
                save(suffix, ForumCacheCodec.span(oldSpan.copy(lease = moved)))
                assertNull(store.findStorySpan(catalogue, endPid, count))
                assertNull(store.readSpan(current, catalogue.fingerprint, span.entryId))
                val foreign = transfer("mixed-span-owner")
                val foreignFingerprint = forumCatalogueFingerprint(foreign, catalogue.entries, catalogue.dependencies)
                assertNull(records.readForumRecord(ForumCacheCodec.key(foreign, "span:$foreignFingerprint:${span.entryId}")))
                save("span:${rebound.fingerprint}:${span.entryId}", ForumCacheCodec.span(oldSpan.copy(catalogueFingerprint = rebound.fingerprint)))
                val mismatch = transfer("wrong-catalogue")
                val mismatchFingerprint = forumCatalogueFingerprint(mismatch, catalogue.entries, catalogue.dependencies)
                assertNull(records.readForumRecord(ForumCacheCodec.key(mismatch, "span:$mismatchFingerprint:${span.entryId}")))
            } finally { source.close() }
        }

    @Test
    fun completeLegacyForumCatalogueRekeysRawFingerprintOnSamePackageAndApprovedOwnerChange() = runBlocking {
        val records = NormalizedSourceStore(context)
        val book = BookIdentity.Remote("org.tsuyomi.test.forum.migration", "thread")
        val firstOwner = SourceSearchStore.digest("first-durable-forum-owner")
        val secondOwner = SourceSearchStore.digest("accepted-replacement-forum-owner")
        val oldLease = ForumSourceLease(book, "thread", "same-package", "same-grant", "legacy-cookie-partition",
            SourceSearchStore.digest("${book.sourceId}\u0000same-package\u0000same-grant\u0000legacy-cookie-partition"), "navigation", "author", 2)
        fun post(pid: String) = ReaderBlock.Post("node-$pid", pid, "author", blocks = listOf(
            ReaderBlock.Paragraph("body-$pid", "Canonical $pid body")))
        val document = ReaderDocument(DocumentIdentity(book, "physical-1", "kept-page-revision"), "Thread",
            listOf(post("start-a"), post("start-b")), kind = ReaderDocumentKind.THREAD_PAGE)
        val candidates = listOf(ForumCatalogueCandidate("b", "Last", "start-b", "start-a", 0),
            ForumCatalogueCandidate("a", "First", "start-a", "start-a", 1))
        val navigation = ForumThreadNavigation(book, "thread", "navigation", listOf(
            ForumNavigationEntry("page-1", "Page", "physical-1", 1, 0, ForumSelectionRole.CANONICAL)))
        val page = ForumPageResult(book, "thread", 1, "author", true, null, true, document, navigation,
            emptyList(), candidates, true, null, ForumCoverEvidence.Absent, 1000)
        val oldDependency = ForumPageDependency(1, "physical-1", "kept-page-revision", "a".repeat(64))
        val oldCatalogue = VerifiedForumCatalogue(oldLease, "f".repeat(64), Instant.EPOCH, listOf(
            VerifiedForumEntry(candidates[0], 1, "physical-1", 1), VerifiedForumEntry(candidates[1], 1, "physical-1", 0)), listOf(oldDependency))
        val encoded = ForumCacheCodec.catalogue(oldCatalogue)
        val legacy = JsonObject((encoded - "catalogueFormat") + ("entries" to JsonArray(encoded.getValue("entries").jsonArray.map {
            val entry = it.jsonObject
            JsonObject(entry + ("candidate" to JsonObject(entry.getValue("candidate").jsonObject - "nextStartPid")))
        })))
        val chapter = document.copy(identity = DocumentIdentity(book, forumOwnerContentId("a"), "kept-span-revision"),
            title = "First", blocks = document.blocks.take(1), kind = ReaderDocumentKind.CHAPTER)
        val oldSpan = VerifiedForumSpan(oldLease, oldCatalogue.fingerprint, "a", "start-a", "start-b", listOf("start-a"),
            listOf(oldDependency), chapter, emptyList())
        val saved = ReaderDocumentSession(chapter, null, ReaderPresentation.SCROLL).navigateToBlock(0, 4).locator
        val boundary = ForumStoryBoundary(oldLease, "start-b", 1, ForumStoryBoundaryKind.LAST_OWNER)
        suspend fun save(key: String, value: JsonObject) = records.writeForumRecord(key, value.toString().encodeToByteArray()) { it() }
        save(SourceSearchStore.digest("old-physical-key"), ForumCacheCodec.page(oldLease, page))
        save(SourceSearchStore.digest("old-catalogue-key"), legacy)
        save(SourceSearchStore.digest("old-span-key"), ForumCacheCodec.span(oldSpan))
        save(SourceSearchStore.digest("old-boundary-key"), ForumCacheCodec.boundary(boundary))
        save(SourceSearchStore.digest("old-index-key"), buildJsonObject {
            put("schema", 1); put("kind", "post-index"); put("lease", ForumCacheCodec.lease(oldLease))
            put("pages", buildJsonObject { put("1", JsonArray(listOf(JsonPrimitive("start-a"), JsonPrimitive("start-b")))) })
        })
        save(ForumCacheCodec.initialKey(book, oldLease.sourceFingerprint), ForumCacheCodec.lease(oldLease))
        fun read(lease: ForumSourceLease, suffix: String): JsonObject = Json.parseToJsonElement(requireNotNull(
            records.readForumRecord(ForumCacheCodec.key(lease, suffix))).decodeToString()).jsonObject
        fun assertReadable(lease: ForumSourceLease): VerifiedForumCatalogue {
            val catalogue = ForumCacheCodec.decodeCatalogue(read(lease, "catalogue"), lease)
            assertNotEquals(oldCatalogue.fingerprint, catalogue.fingerprint)
            assertEquals(listOf("b", "a"), catalogue.entries.map { it.candidate.entryId })
            assertEquals(listOf(null, "start-b"), catalogue.entries.map { it.candidate.nextStartPid })
            val actualPage = ForumCacheCodec.decodePage(read(lease, "page:1"), lease)
            assertEquals(setOf(1), records.forumPageCandidates(lease, (1..908).toSet()))
            assertEquals(listOf(forumPageDependency(actualPage)), catalogue.dependencies)
            assertEquals(forumCatalogueFingerprint(lease, catalogue.entries, catalogue.dependencies), catalogue.fingerprint)
            val span = ForumCacheCodec.decodeSpan(read(lease, "span:${catalogue.fingerprint}:a"), lease)
            assertEquals(catalogue.fingerprint, span.catalogueFingerprint)
            assertEquals(chapter, span.document)
            assertEquals(catalogue.dependencies, span.dependencies)
            val restored = ReaderDocumentSession(span.document, saved, ReaderPresentation.SCROLL).position
            assertEquals(LocatorPrecision.EXACT, restored.precision)
            assertEquals(saved.blockId, restored.locator.blockId)
            assertEquals(saved.characterOffset, restored.locator.characterOffset)
            assertEquals(boundary.copy(lease = lease), ForumCacheCodec.decodeBoundary(read(lease, "story-boundary"), lease))
            assertEquals(JsonArray(listOf(JsonPrimitive("start-a"), JsonPrimitive("start-b"))), read(lease, "post-index").getValue("pages").jsonObject["1"])
            val initial = Json.parseToJsonElement(requireNotNull(records.readForumRecord(
                ForumCacheCodec.initialKey(book, lease.sourceFingerprint))).decodeToString()).jsonObject
            assertEquals(lease, ForumCacheCodec.decodeLease(initial))
            return catalogue
        }
        records.migrateForumOwner(book.sourceId, firstOwner, legacyPackage = oldLease.packageRevision,
            legacyGrant = oldLease.grantRevision, legacyCredential = oldLease.credentialRevision)
        val current = oldLease.copy(credentialRevision = firstOwner, sourceFingerprint = SourceSearchStore.digest("${book.sourceId}\u0000$firstOwner"))
        val samePackage = assertReadable(current)
        assertEquals(oldLease.packageRevision, current.packageRevision)
        records.migrateForumOwner(book.sourceId, secondOwner, previousOwner = firstOwner)
        val transferred = current.copy(credentialRevision = secondOwner, sourceFingerprint = SourceSearchStore.digest("${book.sourceId}\u0000$secondOwner"))
        val replacement = assertReadable(transferred)
        assertNotEquals(samePackage.fingerprint, replacement.fingerprint)
        // Durable rekeying does not assert that either historical lease can execute a live request.
    }

    @Test
    fun verifierMigrationRejectsSavedAndInitialLegacyCachesBeforeOfflineOrOnlineStartup() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val sdk = SourceExtensionClient.open(pkg,
                    SourceGatewayFactory.create(context, pkg, transport(input, requests) {}, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                ExtensionSourceFlowSession(sdk, { throw AssertionError("Cache migration cannot open verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val book = BookIdentity.Remote(installed.manifest.sourceId.value, "86420")
            val summary = SourceBookSummary(book, "Verifier migration thread", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            var captured: InstalledForumReaderSource? = null
            var route: ForumReaderRouteOwner? = null
            try {
                flow.open(installed); flow.prepareBook(summary)
                val source = flow.captureForumSource(installed, book).also { captured = it }
                val initial = source.load(ForumPageTarget.PhysicalPage(1), false, source.limits.deadlineMillis, source.captureOperation())
                val current = source.lease(initial)
                val obsolete = current.copy(verifierVersion = 1)
                assertTrue(source.isCurrent(current))
                assertFalse("The same package/grant/credentials cannot upgrade historical verifier evidence", source.isCurrent(obsolete))
                val media = SourceCoverCacheState(null, book.sourceId, installed.packageSha256, source.credentialPartition)
                val store = flow.forumStore(source, media, summary.canonicalUrl)
                val marker = "obsolete complete-page cache body"
                val original = initial.document.blocks.filterIsInstance<ReaderBlock.Post>().first()
                val obsoletePage = initial.copy(document = initial.document.copy(anchors = emptyMap(), blocks = listOf(
                    original.copy(blocks = listOf(ReaderBlock.Paragraph("obsolete-body", marker))))), postPresentation = emptyList(), postOrder = null)
                val oldLeaseJson = ForumCacheCodec.lease(obsolete).toString()
                val pointerKey = SourceSearchStore.digest("forum-initial\u0000${book.storageKey}\u0000${source.fingerprint}")
                val oldPageKey = SourceSearchStore.digest("$oldLeaseJson\u0000page:1")
                // Historical records predate the stronger native verifier; stage their exact old lease,
                // never bypass the current writer's commit fence to claim freshly verified evidence.
                withContext(Dispatchers.IO) {
                    File(context.noBackupFilesDir, "normalized-source-content/forum/$oldPageKey.json").apply {
                        parentFile!!.mkdirs(); writeText(ForumCacheCodec.page(obsolete, obsoletePage).toString())
                    }
                }
                for (savedLease in listOf(oldLeaseJson, null,
                    oldLeaseJson.replace("\"verifier\":1", "\"verifier\":${current.verifierVersion + 1}"))) {
                    withContext(Dispatchers.IO) {
                        File(context.noBackupFilesDir, "normalized-source-content/forum/$pointerKey.json").writeText(oldLeaseJson)
                    }
                    assertNull("An obsolete initial pointer is a cache miss", store.readInitialLease())
                    try { store.readPage(obsolete, 1); fail("An obsolete lease reached a physical cache read") }
                    catch (_: CancellationException) { }
                    val saved = SavedStateHandle(mapOf(
                        ForumReaderSummaryKey to SourceValueCodec.encodeSummary(summary).toString(),
                        "source.reader.forum.package" to installed.packageSha256,
                        "source.reader.forum.grant" to requireNotNull(installed.effectiveGrantFingerprint),
                        "source.reader.forum.credential" to source.credentialPartition,
                        "source.reader.forum.owner-generation" to source.ownerGeneration,
                    )).apply { if (savedLease != null) set("source.reader.forum.lease", savedLease) }
                    val restoring = ForumReaderRouteOwner(flow, saved).also { route = it }
                    restoring.bind(flow.captureForumSource(installed, book)); restoring.bindMedia(media)
                    val beforeOffline = requests.size
                    restoring.start(installed, offline = true)
                    assertEquals(beforeOffline, requests.size)
                    assertEquals(SourceErrorCode.NETWORK_OFFLINE, restoring.mountedFailure?.code)
                    assertNull(restoring.state?.document)
                    assertFalse(restoring.isRetired)
                    val beforeOnline = requests.size
                    restoring.start(installed, offline = false)
                    assertNull(restoring.mountedFailure)
                    assertNotNull(restoring.state?.document)
                    assertFalse(restoring.state!!.document!!.blocks.flatMap { it.nestedBlocks() }.any { it.canonicalAnchorText()?.contains(marker) == true })
                    assertEquals("Online recovery must re-enter the native verifier, not relabel old page 1", 1,
                        requests.drop(beforeOnline).count { query(it.url)["module"] == "viewthread" && query(it.url)["authorid"] == null && query(it.url)["page"] == "1" })
                    assertEquals(current, store.readInitialLease())
                    assertNull(library.progress(book))
                    assertTrue(library.readerHistoryEntries().isEmpty())
                    restoring.release(); route = null
                }
            } finally { route?.release(); captured?.close(); flow.close() }
        }
    }

    @Test
    fun restoredStartWithoutProgressKeepsPresentationReadProvisionalAndRetainsFailedIntentForRetry() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            lateinit var flow: SourceFlowController
            lateinit var sdk: SourceExtensionClient
            flow = controller { pkg ->
                sdk = SourceExtensionClient.open(pkg,
                    SourceGatewayFactory.create(context, pkg, transport(input, requests) {}, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                ExtensionSourceFlowSession(sdk, { throw AssertionError("Presentation restoration cannot open verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val models = ViewModelStore()
            val lifecycle = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
            val nav = NavHostController(context).apply {
                setLifecycleOwner(lifecycle)
                setViewModelStore(models)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Detail) { composable(Routes.Detail) {}; composable(Routes.Reader) {} }
            }
            val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
            val preferences = (context.applicationContext as TsuyomiApplication).readerPreferencesRepository
            val previousReplies = preferences.forumReplies(book)
            val summary = SourceBookSummary(book, "Presentation restore thread", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            var captured: InstalledForumReaderSource? = null
            var repository: CoverRepository? = null
            try {
                preferences.setForumReplies(book, false)
                flow.open(installed)
                flow.prepareBook(summary)
                val guard = flow.captureForumSource(installed, book).also { captured = it }
                repository = CoverRepositoryFactory.create(context, installed.manifest.capabilities.network.origins,
                    installed.manifest.capabilities.network.maxResponseBytes, book.sourceId, installed.packageSha256, guard.credentialPartition,
                    CoverMediaFetcher { _, _ -> error("Offline presentation restoration cannot fetch media") })
                val media = SourceCoverCacheState(repository, book.sourceId, installed.packageSha256, guard.credentialPartition)
                openForumReader(nav, flow, installed, summary, "thread-86420-page-1")
                val entry = requireNotNull(nav.currentBackStackEntry)
                val original = forumReaderRouteOwner(entry, flow)
                original.bindMedia(media)
                original.start(installed)
                coroutineScope {
                    original.dispatch(this, ForumReaderAction.RepliesEnabled(true))
                    original.dispatch(this, ForumReaderAction.OwnerHeaderVisible(true))
                }
                assertTrue(original.state!!.repliesEnabled)
                assertTrue(original.state!!.ownerHeaderVisible)
                assertNull(library.progress(book))
                val image = original.state!!.document!!.blocks.asSequence().flatMap { it.nestedBlocks() }.filterIsInstance<ReaderBlock.Image>().first()
                original.release()
                val saved = entry.savedStateHandle
                for (failRead in listOf(false, true)) {
                    val entered = CompletableDeferred<Unit>()
                    val release = java.util.concurrent.CountDownLatch(1)
                    val paused = java.util.concurrent.atomic.AtomicBoolean()
                    lateinit var restoring: ForumReaderRouteOwner
                    val readLease = flow.modern.sourceReadLease(installed)
                    val source = InstalledForumReaderSource(installed, book, sdk, readLease, guard.credentialPartition,
                        current = {
                            val current = guard.isCurrent()
                            // The persisted choice is applied to the required offline page, never a second presentation read.
                            if (current && android.os.Looper.myLooper() != android.os.Looper.getMainLooper() &&
                                restoring.state?.loading == true &&
                                paused.compareAndSet(false, true)) {
                                entered.complete(Unit)
                                release.await()
                                if (failRead) throw java.io.IOException("Presentation dependency read failed")
                            }
                            current
                        }, atomicCommit = { action ->
                            val snapshot = requireNotNull(restoring.state)
                            guard.commit(ForumCacheWriteFence(snapshot.lease, snapshot.generation, snapshot.documentGeneration,
                                networkAdmission = { readLease.admit() }, commit = { it() }) {
                                !restoring.isRetired && restoring.state?.let { state ->
                                    !state.retired && state.lease == snapshot.lease && state.generation == snapshot.generation &&
                                        state.documentGeneration == snapshot.documentGeneration
                                } == true
                            }, action)
                            true
                        }, captureReadAuthority = {
                            val operation = guard.captureOperation()
                            ForumReadAuthority(readLease) { action ->
                                operation.admitNetwork()
                                operation.commit(action)
                            }
                        })
                    restoring = ForumReaderRouteOwner(flow, saved)
                    restoring.bind(source)
                    restoring.bindMedia(media)
                    val pending = async { restoring.start(installed, offline = true) }
                    try {
                        withTimeout(10_000) { entered.await() }
                        assertNull(restoring.state?.document)
                        coroutineScope { restoring.loadImage(image, media, this) }
                        assertTrue(restoring.imageStates.isEmpty())
                        assertEquals(true, saved.get<Boolean>("source.reader.forum.replies"))
                        assertEquals(true, saved.get<Boolean>("source.reader.forum.header"))
                        assertNull(library.progress(book))
                        assertTrue(library.readerHistoryEntries().isEmpty())
                        release.countDown()
                        pending.await()
                        if (failRead) {
                            assertNotNull(restoring.mountedFailure)
                            assertNull(restoring.state?.document)
                            assertEquals(true, saved.get<Boolean>("source.reader.forum.replies"))
                            assertEquals(true, saved.get<Boolean>("source.reader.forum.header"))
                            coroutineScope { restoring.retry(this, installed, offline = true) }
                        }
                        assertNull(restoring.mountedFailure)
                        assertNotNull(restoring.state?.document)
                        assertTrue(restoring.state!!.repliesEnabled)
                        assertTrue(restoring.state!!.ownerHeaderVisible)
                        assertNull(library.progress(book))
                        assertTrue(library.readerHistoryEntries().isEmpty())
                    } finally {
                        release.countDown()
                        pending.cancel()
                        pending.join()
                        restoring.release()
                    }
                }
            } finally {
                models.clear()
                repository?.close()
                captured?.close()
                flow.close()
                preferences.setForumReplies(book, previousReplies)
            }
        }
    }

    /** Production Reader/settings in a Compose navigation host; transport alone is controlled. */
    @Test
    @OptIn(ExperimentalTestApi::class)
    fun mountedProviderReplySliderAndExternalFlowReopenPreserveCanonicalBodyPosition() {
        val external = externalProvider()
        val page = JSONObject(external.page1.toString(Charsets.UTF_8))
        val posts = page.getJSONObject("Variables").getJSONArray("postlist")
        // Host-authored wire prose/images, normalized by the unchanged installed producer.
        // Keep the source identity, origins, policy, physical page and canonical PIDs intact.
        for (index in 0 until posts.length()) {
            val post = posts.getJSONObject(index)
            val pid = post.getString("pid")
            val label = if (pid == "9002") "Reply $pid" else "Owner $pid"
            // A 50% seek lands mid-reply, not at its start. Keep the delayed image and its
            // unique caption there so the real viewport, not an offscreen post, observes it.
            val body = "$label canonical body \uD83D\uDE00. "
            val before = if (pid == "9002") 121 else 0
            val prefix = if (before == 0) "" else "<p>${body.repeat(before)}</p>"
            post.put("message", prefix + "<p>$label opening.</p>" +
                "<img src='https://bbs.yamibo.com/data/attachment/forum/provider-ui-$pid.png' " +
                "alt='$label illustration' width='100' height='180'>" +
                "<p>" + body.repeat(240 - before) + "</p>")
        }
        val input = external.copy(page1 = page.toString().toByteArray(Charsets.UTF_8))
        val application = context.applicationContext as TsuyomiApplication
        val preferencesRepository = application.readerPreferencesRepository
        val originalPreferences = runBlocking { preferencesRepository.preferences.first() }
        val originalRequestedFlow = runBlocking { preferencesRepository.requestedFlow(BookIdentity.Remote("org.tsuyomi.yamibo", "86420"), originalPreferences).first() }
        val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
        val originalReplies = runBlocking { preferencesRepository.forumReplies(book) }
        val summary = SourceBookSummary(book, "Controlled mounted provider thread", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val observations = CopyOnWriteArrayList<ReaderLocator>()
        val commits = CopyOnWriteArrayList<ReaderLocator>()
        val captured = AtomicReference<ReaderLocator>()
        val mountedReader = AtomicReference<ForumReaderRouteOwner>()
        val mountedStartup = AtomicReference<Pair<ForumReaderRouteOwner, CompletableDeferred<Unit>>>()
        val replyImageEntered = CompletableDeferred<Unit>()
        val replyImageRelease = CompletableDeferred<Unit>()
        val visible = androidx.compose.runtime.mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        lateinit var flow: SourceFlowController
        var flowCreated = false
        lateinit var installed: VerifiedHxpPackage
        lateinit var media: SourceCoverCacheState
        var repository: CoverRepository? = null
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        fun progress() = runBlocking { library.progress(book) }
        fun captureMounted(): ReaderLocator {
            captured.set(null)
            // Slider preview may still own pointer 0; use the real accessible bookmark action without another DOWN.
            composeRule.onNodeWithContentDescription("添加书签").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            return requireNotNull(captured.get()) { "Mounted Reader did not capture its canonical body" }
        }
        fun sameBody(expected: ReaderLocator, actual: ReaderLocator) {
            assertEquals(LocatorPrecision.EXACT, actual.precision)
            assertEquals(expected.document, actual.document)
            assertEquals(expected.blockId, actual.blockId)
            assertEquals(expected.textAnchorDigest, actual.textAnchorDigest)
            assertEquals(expected.characterOffset, actual.characterOffset)
        }
        // A restored measured page may contain only an illustration; its native alternative text is body semantics too.
        fun mountedText(): String {
            val surfaceBounds = composeRule.onNodeWithTag("reader-content-surface").fetchSemanticsNode().boundsInRoot
            val nodes = composeRule.onAllNodes(
                hasAnyAncestor(hasTestTag("reader-content-surface")), useUnmergedTree = true,
            )
            return nodes.fetchSemanticsNodes().filterIndexed { index, node ->
                nodes[index].isDisplayed() && node.boundsInRoot.overlaps(surfaceBounds)
            }.flatMap { node ->
                node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text } +
                    node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
            }.joinToString("\n")
        }
        fun selectCompleteReplies(previousOwner: ForumReaderRouteOwner? = null) {
            composeRule.waitUntil {
                mountedStartup.get()?.let { (reader, _) -> reader !== previousOwner && reader === mountedReader.get() } == true
            }
            val startup = requireNotNull(mountedStartup.get()).second
            // Compose's test scheduler owns LaunchedEffect continuations; pump it while the real native startup settles.
            composeRule.waitUntil(timeoutMillis = 10_000) { startup.isCompleted }
            composeRule.waitUntil {
                mountedReader.get()?.let { reader ->
                    reader !== previousOwner && !reader.initialLoading &&
                        (reader.state?.document != null && reader.state?.loading == false ||
                            reader.state?.failure != null || reader.mountedFailure != null)
                } == true
            }
            val reader = requireNotNull(mountedReader.get())
            fun assertHealthy() {
                val failure = reader.mountedFailure
                val engineFailure = reader.state?.failure
                assertTrue("Mounted forum failed: code=${failure?.code}; stage=${failure?.diagnostic?.stage}; safeCode=${failure?.diagnostic?.safeCode}; kind=${engineFailure?.kind}; reason=${engineFailure?.reason}",
                    failure == null && engineFailure == null)
            }
            assertHealthy()
            assertNotNull(reader.state?.document)
            // This seek fixture needs physical order; explicitly choose it on the first entry.
            if (reader.state?.repliesEnabled != true) {
                assertTrue(reader.state?.capabilities?.let { it.ownerMode && it.repliesMode && it.ownerCatalogue } == true)
                composeRule.onNodeWithText("目录").performClick()
                composeRule.onNodeWithText("帖子阅读").performClick()
                for (label in listOf("启用楼主目录", "显示完整回复", "显示楼主信息")) {
                    composeRule.onNode(hasText(label) and isToggleable() and hasClickAction())
                        .performScrollTo().assertIsDisplayed().assertIsEnabled()
                }
                composeRule.onNodeWithText("完成").assertIsDisplayed().assertIsEnabled()
                composeRule.onNode(hasText("显示完整回复") and isToggleable() and hasClickAction())
                    .assertIsEnabled().assertIsOff().performScrollTo().assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                // The production mode action launches a separate native page/projection operation, not a preview gesture.
                composeRule.waitUntil(timeoutMillis = 10_000) {
                    reader.state?.let { it.repliesEnabled && !it.loading || it.failure != null } == true || reader.mountedFailure != null
                }
                assertHealthy()
                assertTrue(reader.state?.repliesEnabled == true && reader.state?.loading == false)
                composeRule.onNodeWithText("完成").assertIsDisplayed().assertIsEnabled().performClick()
            }
        }
        try {
            main {
                preferencesRepository.setFlowOverride(book, null)
                preferencesRepository.setForumReplies(book, false)
                preferencesRepository.update(PortableReaderPreferences(flow = "scroll", fontScale = 1.0,
                    lineHeight = 1.5, theme = "paper", immersive = false, lockPortrait = false))
                installed = install(input)
                val wire = transport(input, requests) {}
                flow = controller { pkg ->
                    val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                        nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                    ExtensionSourceFlowSession(client, { throw AssertionError("Mounted Reader must not use browser verification") },
                        SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
                }
                flowCreated = true
                val openResult = flow.open(installed)
                assertTrue("Installed source open result=$openResult; activePackage=${flow.operationPackage?.packageSha256}; modernFailure=${flow.modern.failure}",
                    openResult in setOf(SourceSessionOpenResult.OPENED, SourceSessionOpenResult.ALREADY_OPEN, SourceSessionOpenResult.PACKAGE_CHANGED))
                flow.prepareBook(summary)
                val credential = SourceGatewayFactory.durableOwner(context, installed)
                val imageBytes = ByteArrayOutputStream().use { bytes ->
                    val bitmap = Bitmap.createBitmap(100, 180, Bitmap.Config.ARGB_8888)
                    try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) } finally { bitmap.recycle() }
                    bytes.toByteArray()
                }
                repository = CoverRepositoryFactory.create(context, installed.manifest.capabilities.network.origins,
                    installed.manifest.capabilities.network.maxResponseBytes, book.sourceId, installed.packageSha256, credential,
                    CoverMediaFetcher { url, _ ->
                        if (url.contains("provider-ui-9002.png")) { replyImageEntered.complete(Unit); replyImageRelease.await() }
                        CoverMediaPayload(imageBytes, "image/png")
                    })
                media = SourceCoverCacheState(repository, book.sourceId, installed.packageSha256, credential)
            }
            composeRule.setContent {
                if (visible.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 760.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val nav = rememberNavController()
                        val scope = rememberCoroutineScope()
                        val preferences by preferencesRepository.preferences.collectAsState(originalPreferences)
                        // Only the entry/re-entry launch card is test hosting; both exercised screens are production.
                        NavHost(nav, startDestination = Routes.Detail, enterTransition = { androidx.compose.animation.EnterTransition.None },
                            exitTransition = { androidx.compose.animation.ExitTransition.None },
                            popEnterTransition = { androidx.compose.animation.EnterTransition.None },
                            popExitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.Detail) {
                                Column {
                                    TsuyomiButton(summary.title, onClick = { scope.launch {
                                        openForumReader(nav, flow, installed, summary, "thread-86420-page-1".takeIf { mountedReader.get() == null })
                                    } })
                                    TsuyomiButton("阅读默认值", onClick = { nav.navigate(Routes.ReaderSettings) })
                                }
                            }
                            composable(Routes.ReaderSettings) {
                                Column(Modifier.fillMaxSize()) {
                                    TsuyomiTopBar(title = "阅读默认值", onNavigateUp = { nav.navigateUp() })
                                    ReaderDefaultsScreen(preferences, environment,
                                        onPreferencesChanged = { value -> scope.launch { preferencesRepository.update(value) } },
                                        modifier = Modifier.weight(1f))
                                }
                            }
                            composable(Routes.Reader) { entry ->
                                val reader = remember(entry) { forumReaderRouteOwner(entry, flow).also(mountedReader::set) }
                                val startup = remember(reader) { CompletableDeferred<Unit>().also { mountedStartup.set(reader to it) } }
                                reader.bindMedia(media)
                                DisposableEffect(reader) { onDispose(reader::release) }
                                LaunchedEffect(reader) {
                                    reader.start(installed)
                                    startup.complete(Unit)
                                }
                                val state = reader.state
                                val imageGeneration = reader.imageGeneration
                                val requested by preferencesRepository.requestedFlow(book, preferences).collectAsState(null)
                                ReaderScreen(
                                    bookIdentity = book, document = state?.document,
                                    loading = reader.initialLoading || state?.loading != false || requested == null,
                                    failure = reader.mountedFailure, restoredLocator = state?.locator,
                                    restorationGeneration = state?.documentGeneration ?: 0L,
                                    navigationTargets = emptyList(), currentContentId = state?.document?.identity?.contentId.orEmpty(),
                                    bookmarks = emptyList(), onToggleBookmark = captured::set,
                                    onRemoveBookmark = { scope.launch { flow.removeBookmark(it) } },
                                    onSelectBookmark = { reader.selectLocator(scope, it) }, onReturnToOrigin = { reader.selectLocator(scope, it) },
                                    requestedFlow = requested?.flow ?: "scroll", hasFlowOverride = requested?.overridden == true,
                                    onFlowOverrideChanged = { value -> scope.launch { preferencesRepository.setFlowOverride(book, value) } },
                                    onSelectContent = { target -> state?.let { ForumReaderBinding(it) { action -> reader.dispatch(scope, action) }.select(target) } },
                                    onNavigateLink = { target -> if (target is ReaderLinkTarget.Internal) reader.navigateLink(scope, target) },
                                    onNavigateUp = { nav.navigateUp() }, imageStates = reader.imageStates,
                                    imageVisibilityGeneration = imageGeneration,
                                    onImageVisible = { reader.loadImage(it, media, scope) },
                                    onRetryImage = { reader.loadImage(it, media, scope, retry = true) },
                                    onImageHidden = { reader.hideImage(it, imageGeneration) },
                                    onLocatorChanged = { locator, precision ->
                                        observations += locator
                                        val generation = state?.documentGeneration ?: 0L
                                        scope.launch { if (reader.saveProgress(locator, precision, generation)) commits += locator }
                                    },
                                    preferences = preferences, onPreferencesChanged = { value -> scope.launch { preferencesRepository.update(value) } },
                                    onRetry = { reader.retry(scope, installed, offline = false) },
                                    onUseOfflineCache = { reader.retry(scope, installed, offline = true) },
                                    onOpenVerification = { throw AssertionError("Unexpected verification") },
                                    onDismissFailure = reader::dismissFailure,
                                    forum = state?.let { ForumReaderBinding(it) { action -> reader.dispatch(scope, action) } },
                                )
                            }
                        }
                    } }
                }
            }
            composeRule.onNodeWithText(summary.title).performClick()
            selectCompleteReplies()
            composeRule.onNodeWithTag("reader-document-scroll").assertIsDisplayed()
            assertTrue(mountedText().contains("Owner 9001"))
            composeRule.waitUntil {
                val ownerImages = mountedReader.get().state!!.document!!.blocks.filterIsInstance<ReaderBlock.Post>()
                    .single { it.postId == "9001" }.blocks.filterIsInstance<ReaderBlock.Image>()
                ownerImages.isNotEmpty() && ownerImages.all { mountedReader.get().imageStates[it.blockId] is CoverUiState.Ready }
            }
            val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
            slider.performTouchInput { down(Offset(width * 0.05f, centerY)); up() }
            composeRule.waitUntil { commits.isNotEmpty() }
            val origin = captureMounted()
            val originProgress = progress()
            val originText = mountedText()
            val requestCount = requests.size
            val writeCount = commits.size
            val observationCount = observations.size
            repeat(2) { attempt ->
                slider.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.5f, centerY)) }
                composeRule.onNodeWithText("Reply 9002 opening.", substring = true).assertIsDisplayed()
                val bodyId = composeRule.onNodeWithText("Reply 9002 opening.", substring = true).fetchSemanticsNode().id
                val heldTarget = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
                if (attempt == 0) {
                    composeRule.waitUntil { replyImageEntered.isCompleted }
                    replyImageRelease.complete(Unit)
                    composeRule.waitUntil { mountedReader.get().imageStates.values.any { it is CoverUiState.Ready } &&
                        mountedReader.get().state!!.document!!.blocks.filterIsInstance<ReaderBlock.Post>().single { it.postId == "9002" }
                            .blocks.filterIsInstance<ReaderBlock.Image>().all { mountedReader.get().imageStates[it.blockId] is CoverUiState.Ready } }
                }
                assertEquals(bodyId, composeRule.onNodeWithText("Reply 9002 opening.", substring = true).assertIsDisplayed().fetchSemanticsNode().id)
                assertEquals(heldTarget, slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, 0f)
                sameBody(origin, captureMounted()) // Bookmark capture while held is the committed origin, not the preview.
                pressBack()
                slider.performTouchInput { up() }
                sameBody(origin, captureMounted())
                assertEquals(originText, mountedText())
                assertEquals(originProgress, progress())
                assertEquals(writeCount, commits.size)
                assertEquals(observationCount, observations.size)
                assertEquals(requestCount, requests.size)
            }
            slider.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.5f, centerY)) }
            val previewText = mountedText()
            assertTrue(previewText.contains("Reply 9002"))
            slider.performTouchInput { up() }
            composeRule.waitUntil { commits.size == writeCount + 1 }
            val released = captureMounted()
            assertEquals("9002", released.blockId)
            sameBody(released, commits.last())
            assertEquals(previewText, mountedText())
            assertEquals(observationCount + 1, observations.size)
            assertEquals(requestCount, requests.size) // A loaded Slider target must not reparse provider pages.
            // Obtain an actual nonzero owner-body position from touch input, not a generated locator.
            slider.performTouchInput { down(Offset(width * 0.02f, centerY)); up() }
            // Slider release is asynchronous; wait for the mounted owner before starting another native gesture.
            composeRule.waitUntil { observations.lastOrNull()?.blockId == "9001" }
            composeRule.waitForIdle()
            val scroller = composeRule.onNodeWithTag("reader-document-scroll")
            val bodyBounds = scroller.fetchSemanticsNode().boundsInRoot
            val topChrome = composeRule.onNodeWithTag("reader-top-chrome").fetchSemanticsNode().boundsInRoot
            val bottomChrome = composeRule.onNodeWithTag("reader-bottom-chrome").fetchSemanticsNode().boundsInRoot
            val exposedTop = (topChrome.bottom - bodyBounds.top).coerceIn(0f, bodyBounds.height)
            val exposedBottom = (bottomChrome.top - bodyBounds.top).coerceIn(exposedTop, bodyBounds.height)
            assertTrue("Reader chrome leaves no exposed body for a native swipe", exposedBottom > exposedTop)
            // The LazyColumn extends behind chrome; native input must start and end inside the exposed body.
            scroller.performTouchInput {
                swipeUp(startY = exposedTop + (exposedBottom - exposedTop) * 0.85f,
                    endY = exposedTop + (exposedBottom - exposedTop) * 0.15f)
            }
            composeRule.waitForIdle()
            // Scroll publication excludes an active fling; capture only after a real nonzero body position is observed.
            composeRule.waitUntil {
                observations.lastOrNull()?.let {
                    it.blockId == "9001" && it.precision == LocatorPrecision.EXACT && (it.characterOffset ?: 0) > 0
                } == true
            }
            composeRule.waitForIdle()
            val saved = captureMounted()
            assertEquals("9001", saved.blockId)
            assertEquals(LocatorPrecision.EXACT, saved.precision)
            assertTrue(requireNotNull(saved.characterOffset) > 0)
            composeRule.waitUntil { progress()?.locator?.let { it.blockId == saved.blockId && it.characterOffset == saved.characterOffset } == true }
            val durable = progress()
            for ((requestedFlow, label) in listOf("paged" to "分页", "dual" to "双页", "scroll" to "连续滚动")) {
                val previousOwner = mountedReader.get()
                composeRule.onNodeWithContentDescription("返回").performClick()
                composeRule.onNodeWithText("阅读默认值").performClick()
                composeRule.onNodeWithText(label).performScrollTo().performClick()
                composeRule.waitUntil { runBlocking { preferencesRepository.preferences.first().flow == requestedFlow } }
                composeRule.onNodeWithContentDescription("返回").performClick()
                assertEquals(durable, progress())
                composeRule.onNodeWithText(summary.title).performClick()
                selectCompleteReplies(previousOwner)
                assertTrue(previousOwner.isRetired)
                when (requestedFlow) {
                    "scroll" -> composeRule.onNodeWithTag("reader-document-scroll").assertIsDisplayed()
                    "paged" -> composeRule.onNodeWithTag("reader-page-column-0").assertIsDisplayed()
                    "dual" -> composeRule.onNodeWithTag("reader-page-column-1").assertIsDisplayed()
                }
                sameBody(saved, requireNotNull(mountedReader.get().state?.locator))
                // Native image readiness is independent of route startup and measured page-column mounting.
                composeRule.waitUntil { mountedText().contains("Owner 9001") }
                assertTrue(mountedText().contains("Owner 9001"))
                sameBody(saved, captureMounted())
                assertEquals(durable, progress())
            }
        } finally {
            replyImageRelease.complete(Unit)
            composeRule.runOnIdle { visible.value = false }
            main { if (flowCreated) flow.close(); repository?.close() }
            runBlocking {
                preferencesRepository.setFlowOverride(book, originalRequestedFlow.flow.takeIf { originalRequestedFlow.overridden })
                preferencesRepository.setForumReplies(book, originalReplies)
                preferencesRepository.update(originalPreferences)
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun productionForumRouteMountsEveryFlowBeforeInputAndStartsOnlyEligibleAdjacentPreload() {
        val external = externalProvider()
        fun proseOnly(bytes: ByteArray): ByteArray {
            val page = JSONObject(bytes.toString(Charsets.UTF_8))
            val posts = page.getJSONObject("Variables").getJSONArray("postlist")
            for (index in 0 until posts.length()) {
                val post = posts.getJSONObject(index)
                // Keep this a physical-page fixture: owner catalogue discovery also reads post links.
                val original = post.getString("message")
                    .replace(Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("</?a\\b[^>]*>", RegexOption.IGNORE_CASE), "")
                post.put("message", "<p>Mounted ${post.getString("pid")} canonical body. " + "Measured reader prose. ".repeat(80) + "</p>" + original)
            }
            return page.toString().toByteArray(Charsets.UTF_8)
        }
        val input = external.copy(page1 = proseOnly(external.page1), page2 = proseOnly(external.page2))
        val preferencesRepository = (context.applicationContext as TsuyomiApplication).readerPreferencesRepository
        val originalPreferences = runBlocking { preferencesRepository.preferences.first() }
        val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
        val originalFlow = runBlocking { preferencesRepository.requestedFlow(book, originalPreferences).first() }
        val summary = SourceBookSummary(book, "Production mounted forum", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val publications = java.util.concurrent.atomic.AtomicInteger()
        val mountedReader = AtomicReference<ForumReaderRouteOwner>()
        val firstContent = AtomicReference<String>()
        val boundaryEntered = CompletableDeferred<Unit>()
        val boundaryRelease = CompletableDeferred<Unit>()
        val preloadEntered = AtomicReference(CompletableDeferred<Unit>())
        val preloadRelease = AtomicReference(CompletableDeferred<Unit>())
        val visible = androidx.compose.runtime.mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        lateinit var flow: SourceFlowController
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        val coverCache = SourceCoverCache(context)
        var flowCreated = false
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        fun progress() = runBlocking { library.progress(book) }
        fun bodyRequests(page: String) = requests.count { request ->
            val values = query(request.url)
            values["module"] == "viewthread" && values["authorid"] == null && values["page"] == page
        }
        fun awaitMounted(reader: ForumReaderRouteOwner, minimumGeneration: Long, physicalPage: Int) {
            composeRule.waitUntil(timeoutMillis = 10_000) {
                val state = reader.state
                state != null && state.documentGeneration >= minimumGeneration && !reader.initialLoading && !state.loading &&
                    reader.mountedDocumentGeneration == state.documentGeneration &&
                    (state.unit as? ForumReadingUnit.Physical)?.page == physicalPage &&
                    state.locator != null && progress()?.locator == state.locator
            }
            assertNull(reader.mountedFailure)
            assertNull(reader.state!!.failure)
            assertEquals(LocatorPrecision.EXACT, reader.state!!.locationPrecision)
        }
        try {
            main {
                preferencesRepository.setFlowOverride(book, null)
                preferencesRepository.update(PortableReaderPreferences(flow = "scroll", fontScale = 1.0,
                    lineHeight = 1.5, theme = "paper", immersive = false, lockPortrait = false))
                installed = install(input)
                installer = SourceInstallController(context, library)
                assertNotNull(installer.activateInstalledSource(book.sourceId))
                val wire = transport(input, requests) {
                    val values = query(requests.last().url)
                    if (values["authorid"] != null && !boundaryEntered.isCompleted) {
                        boundaryEntered.complete(Unit)
                        boundaryRelease.await()
                    }
                    if (values["module"] == "viewthread" && values["authorid"] == null && values["page"] == "2") {
                        preloadEntered.get().complete(Unit)
                        preloadRelease.get().await()
                    }
                }
                flow = controller { pkg ->
                    val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                        nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                    ExtensionSourceFlowSession(client, { throw AssertionError("Mount/preload must not open verification") },
                        SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
                }
                flowCreated = true
                assertTrue(flow.open(installed) in setOf(SourceSessionOpenResult.OPENED, SourceSessionOpenResult.ALREADY_OPEN, SourceSessionOpenResult.PACKAGE_CHANGED))
                flow.prepareBook(summary)
            }
            composeRule.setContent {
                if (visible.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 760.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val nav = rememberNavController()
                        val scope = rememberCoroutineScope()
                        val preferences by preferencesRepository.preferences.collectAsState(originalPreferences)
                        val routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library,
                            { publications.incrementAndGet(); Unit }) }
                        NavHost(nav, startDestination = Routes.Detail,
                            enterTransition = { androidx.compose.animation.EnterTransition.None }, exitTransition = { androidx.compose.animation.ExitTransition.None },
                            popEnterTransition = { androidx.compose.animation.EnterTransition.None }, popExitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.Detail) {
                                TsuyomiButton(summary.title, { scope.launch { openForumReader(nav, flow, installed, summary, firstContent.get()) } })
                            }
                            composable(Routes.Reader) { entry ->
                                val reader = remember(entry) { forumReaderRouteOwner(entry, flow) }
                                androidx.compose.runtime.SideEffect { mountedReader.set(reader) }
                                ForumReaderRoute(entry, routes, nav, preferences,
                                    { value -> scope.launch { preferencesRepository.update(value) } })
                            }
                        }
                    } }
                }
            }
            for ((index, requestedFlow) in listOf("scroll", "paged", "dual").withIndex()) {
                main { preferencesRepository.update(PortableReaderPreferences(flow = requestedFlow, fontScale = 1.0,
                    lineHeight = 1.5, theme = "paper", immersive = false, lockPortrait = false)) }
                val beforePreload = bodyRequests("2")
                val beforePublications = publications.get()
                preloadEntered.set(CompletableDeferred())
                preloadRelease.set(CompletableDeferred())
                val previous = mountedReader.get()
                composeRule.onNodeWithText(summary.title).performClick()
                composeRule.waitUntil { mountedReader.get()?.let { it !== previous } == true }
                val reader = mountedReader.get()
                if (index == 0) {
                    composeRule.waitUntil(timeoutMillis = 10_000) { boundaryEntered.isCompleted }
                    composeRule.onNodeWithTag("reader-content-surface").assertDoesNotExist()
                    assertNull(reader.mountedDocumentGeneration)
                    assertNull(progress())
                    assertEquals(beforePreload, bodyRequests("2"))
                    boundaryRelease.complete(Unit)
                }
                awaitMounted(reader, 1L, 1)
                firstContent.set(reader.state!!.navigation!!.canonical(1)!!.contentId)
                when (requestedFlow) {
                    "scroll" -> composeRule.onNodeWithTag("reader-document-scroll").assertIsDisplayed()
                    "paged" -> composeRule.onNodeWithTag("reader-page-column-0").assertIsDisplayed()
                    "dual" -> composeRule.onNodeWithTag("reader-page-column-1").assertIsDisplayed()
                }
                // No Reader viewport action has occurred; this is the production settled-preload effect.
                composeRule.waitUntil(timeoutMillis = 10_000) { preloadEntered.get().isCompleted }
                assertEquals(beforePreload + 1, bodyRequests("2"))
                assertEquals(1, (reader.state!!.unit as ForumReadingUnit.Physical).page)
                assertEquals(beforePublications + 1, publications.get())
                assertEquals(listOf(book), runBlocking { library.readerHistoryEntries() }.map { it.book.identity })
                val firstState = requireNotNull(reader.state)
                val firstProgress = requireNotNull(progress())
                // Claim the still-pending preload through the visible Next action.
                composeRule.onNodeWithTag("reader-bottom-action-下一章").assertIsDisplayed().assertIsEnabled().performClick()
                composeRule.waitUntil(timeoutMillis = 10_000) { reader.state?.loading == true }
                composeRule.onNodeWithText("Mounted 9001", substring = true).assertIsDisplayed()
                val pending = requireNotNull(reader.state)
                assertEquals(firstState.document, pending.document)
                assertEquals(firstState.unit, pending.unit)
                assertEquals(firstState.documentGeneration, reader.mountedDocumentGeneration)
                assertEquals(firstState.locator, pending.locator)
                assertEquals(firstProgress, progress())
                assertEquals(beforePublications + 1, publications.get())

                preloadRelease.get().complete(Unit)
                awaitMounted(reader, firstState.documentGeneration + 1, 2)
                composeRule.onNodeWithText("Mounted 9004", substring = true).assertIsDisplayed()
                composeRule.waitUntil { publications.get() == beforePublications + 2 }
                assertEquals("$requestedFlow: Next reuses the in-flight page 2 acquisition", beforePreload + 1, bodyRequests("2"))
                val previousGeneration = reader.state!!.documentGeneration
                val previousDocument = requireNotNull(reader.state!!.document)
                val previousLocator = requireNotNull(progress()).locator
                main { coroutineScope { reader.retry(this, installed, offline = false) } }
                awaitMounted(reader, previousGeneration + 1, 2)
                composeRule.waitUntil { publications.get() == beforePublications + 3 }
                assertEquals("$requestedFlow: retry acquires page 2 again", beforePreload + 2, bodyRequests("2"))
                assertEquals(previousDocument, reader.state!!.document)
                val reboundGeneration = reader.state!!.documentGeneration
                main { coroutineScope { reader.dispatch(this, ForumReaderAction.ObservedLocator(previousGeneration,
                    previousDocument, previousLocator, LocatorPrecision.EXACT)) } }
                assertEquals(reboundGeneration, reader.mountedDocumentGeneration)
                assertTrue(requests.none { query(it.url)["page"]?.toIntOrNull()?.let { page -> page > 2 } == true })
                composeRule.onNodeWithContentDescription("返回").performClick()
                // Keep page 2 cold for the next flow; the foreground load and retry can persist it.
                val pageKey = ForumCacheCodec.key(firstState.lease, "page:2")
                val cachedPage = File(context.noBackupFilesDir, "normalized-source-content/forum/$pageKey.json")
                assertTrue(!cachedPage.exists() || cachedPage.delete())
            }
        } finally {
            boundaryRelease.complete(Unit)
            preloadRelease.get().complete(Unit)
            composeRule.runOnIdle { visible.value = false }
            main { if (flowCreated) flow.close(); coverCache.clear() }
            runBlocking {
                preferencesRepository.setFlowOverride(book, originalFlow.flow.takeIf { originalFlow.overridden })
                preferencesRepository.update(originalPreferences)
            }
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun modernHomeTabIntentStartsBeforeMotionAndRetargetsWithoutGestureOrLateResponseReplay() {
        val input = externalProvider(needHome = true)
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val entered60 = CompletableDeferred<Unit>()
        val release60 = CompletableDeferred<Unit>()
        val settled60 = CompletableDeferred<Unit>()
        val entered49 = CompletableDeferred<Unit>()
        val release49 = CompletableDeferred<Unit>()
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val sourceId = "org.tsuyomi.yamibo"
        val original = preferences.getString(sourceId, null)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        lateinit var flow: SourceFlowController
        lateinit var homeEntry: androidx.navigation.NavBackStackEntry
        val coverCache = SourceCoverCache(context)
        var flowCreated = false
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        fun tab(board: String) = composeRule.onNode(hasTestTag("tsuyomi-tab-$board") and
            hasAnyAncestor(hasTestTag("source-home-primary-tabs")))
        fun awaitBeforeMotion(label: String, condition: () -> Boolean) {
            composeRule.waitUntil(conditionDescription = label, timeoutMillis = 10_000) {
                composeRule.mainClock.scheduler.runCurrent()
                condition()
            }
        }
        fun assertQuery(board: String) {
            val page = requireNotNull(flow.modern.home)
            assertEquals(mapOf("board" to board, "type" to "all"), page.selectedFilters)
            assertEquals(board, flow.modern.homePrimary)
            assertTrue(page.sections.flatMap { it.items }.all {
                it.summary.identity.sourceId == sourceId && it.thread?.boardId == board
            })
            assertNull(flow.modern.failure)
        }
        try {
            main {
                preferences.edit().remove(sourceId).commit()
                install(input)
                installer = SourceInstallController(context, library)
                installer.restoreInstalled()
                installed = requireNotNull(installer.activateInstalledSource(sourceId))
                flow = homeFlow(input, requests) {
                    when (query(requests.last().url)["fid"]) {
                        "60" -> if (entered60.complete(Unit)) {
                            // Let an already-entered response arrive even after its selection is cancelled.
                            requireNotNull(kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job])
                                .invokeOnCompletion { settled60.complete(Unit) }
                            withContext(kotlinx.coroutines.NonCancellable) {
                                withTimeout(10_000) { release60.await() }
                            }
                        }
                        "49" -> if (entered49.complete(Unit)) withTimeout(10_000) { release49.await() }
                    }
                }
                flowCreated = true
                flow.open(installed)
                flow.modern.loadHome(selected = mapOf("board" to "55", "type" to "all"))
                assertQuery("55")
            }
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val nav = rememberNavController()
                        val routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        NavHost(nav, startDestination = Routes.SourceHome,
                            enterTransition = { androidx.compose.animation.EnterTransition.None },
                            exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.SourceHome) { entry ->
                                androidx.compose.runtime.SideEffect { homeEntry = entry }
                                ModernSourceHome(routes, nav, installed, entry, list = false)
                            }
                        }
                    } }
                }
            }
            tab("55").assertIsDisplayed().assertIsSelected()
            composeRule.mainClock.autoAdvance = false
            tab("60").assertIsDisplayed().performClick()
            awaitBeforeMotion("Explicit board 60 GET must enter before Pager settlement") { entered60.isCompleted }
            assertEquals("60", flow.modern.homePrimary)
            tab("55").assertIsSelected() // The old rendered tab has not moved, despite the new business selection.
            assertEquals(listOf("55", "60"), requests.map { query(it.url)["fid"] })

            // Return to A before B can settle or answer, then retarget another cold board with motion still paused.
            tab("55").performClick()
            awaitBeforeMotion("Interrupted A-B-A must restore A's admitted query") {
                !flow.modern.working && flow.modern.home?.selectedFilters?.get("board") == "55"
            }
            assertEquals(2, requests.size)
            tab("49").assertIsDisplayed().performClick()
            awaitBeforeMotion("Retargeted board 49 GET must also enter before settlement") { entered49.isCompleted }
            tab("55").assertIsSelected()
            assertEquals("49", flow.modern.homePrimary)
            assertEquals(listOf("55", "60", "49"), requests.map { query(it.url)["fid"] })

            composeRule.mainClock.autoAdvance = true
            composeRule.waitForIdle()
            tab("49").assertIsSelected()
            assertFalse(release49.isCompleted)
            release49.complete(Unit)
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home?.selectedFilters?.get("board") == "49" }
            main { assertQuery("49") }
            release60.complete(Unit)
            composeRule.waitUntil(timeoutMillis = 10_000) { settled60.isCompleted }
            composeRule.waitForIdle()
            main { assertQuery("49") }
            assertEquals("Settling or a late cancelled response must not issue another read", 3, requests.size)

            // A real drag back to the admitted adjacent board must select once, using its existing cache.
            composeRule.onNodeWithTag("source-home-pager").performTouchInput { swipeLeft() }
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home?.selectedFilters?.get("board") == "55" }
            composeRule.waitForIdle()
            tab("55").assertIsSelected()
            main { assertQuery("55") }
            assertEquals(3, requests.size)

            // Business-driven synchronization must not be mistaken for a user gesture back to the old page.
            main {
                flow.modern.selectHomePrimary("49", homeEntry.id)
                assertQuery("49")
            }
            composeRule.waitForIdle()
            main { assertQuery("49") }
            tab("49").assertIsSelected()
            main {
                assertQuery("49")
                assertTrue(library.readerHistoryEntries().isEmpty())
            }
            assertEquals(3, requests.size)
            assertTrue(requests.all { it.method == NetworkMethod.GET })
        } finally {
            release60.complete(Unit)
            release49.complete(Unit)
            composeRule.mainClock.autoAdvance = true
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { if (flowCreated) flow.close(); coverCache.clear() }
            preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
        }
    }

    private fun standardHomeCatalogue(): Provider {
        val external = externalProvider(needHome = true)
        val homeWire = JSONObject(requireNotNull(external.home).toString(Charsets.UTF_8))
        val variables = homeWire.getJSONObject("board49").getJSONObject("Variables")
        val template = variables.getJSONArray("forum_threadlist").getJSONObject(0).toString()
        variables.put("tpp", "24")
        variables.getJSONObject("forum").put("threads", "48")
        variables.put("forum_threadlist", JSONArray().apply {
            repeat(24) { index ->
                put(JSONObject(template).put("tid", (87400 + index).toString())
                    .put("subject", "Anchor catalogue ${index.toString().padStart(2, '0')}"))
            }
        })
        return external.copy(home = homeWire.toString().toByteArray(Charsets.UTF_8))
    }

    private fun assertBookLayout(firstTag: String, secondTag: String, list: Boolean) {
        val firstBook = composeRule.onNodeWithTag(firstTag)
        val secondBook = composeRule.onNodeWithTag(secondTag)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            if (!firstBook.isDisplayed() || !secondBook.isDisplayed()) return@waitUntil false
            val first = firstBook.getUnclippedBoundsInRoot()
            val second = secondBook.getUnclippedBoundsInRoot()
            if (list) second.left == first.left && second.top >= first.bottom
            else second.top == first.top && second.left >= first.right
        }
    }

    @Test
    fun modernStandardHomeLayoutToggleUpdatesMountedRoute() {
        val input = standardHomeCatalogue()
        val application = context.applicationContext as TsuyomiApplication
        val layouts = application.libraryPreferencesRepository
        val sourceId = "org.tsuyomi.yamibo"
        val profile = DisplayProfile.STANDARD.name
        fun savedList() = runBlocking { layouts.preferences.first().sourceHomeList(sourceId, profile) }
        val originalLayout = savedList()
        val filters = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val originalFilters = filters.getString(sourceId, null)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val coverCache = SourceCoverCache(context)
        val installer = SourceInstallController(context, library)
        val book = BookIdentity.Remote(sourceId, "86420")
        val detailReads = CopyOnWriteArrayList<HostHttpRequest>()
        val thread = transport(input, detailReads) {}
        val flow = homeController(FixtureTransport { request ->
            val parameters = query(request.url)
            if (parameters["module"] == "forumdisplay") {
                requests += request
                val response = homeWire(input, request)
                if (parameters["page"] == "1") {
                    response.getJSONObject("Variables").getJSONArray("forum_threadlist").getJSONObject(9)
                        .put("tid", book.remoteBookId)
                }
                HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "application/json; charset=utf-8"),
                    response.toString().toByteArray(Charsets.UTF_8))
            } else {
                require(parameters["module"] == "viewthread" && parameters["tid"] == book.remoteBookId || parameters["goto"] == "findpost")
                thread.execute(request)
            }
        })
        val models = ViewModelStore()
        val detail = AtomicReference<SourceDetailRouteOwner>()
        lateinit var libraryFlow: LibraryFlowController
        lateinit var localBook: LocalBookFlow
        lateinit var imports: PublicationImportCoordinator
        lateinit var nav: NavHostController
        fun assertLayout(list: Boolean) {
            assertBookLayout("source-home-book-87400", "source-home-book-87401", list)
            assertEquals(list, savedList())
        }
        try {
            runBlocking {
                layouts.updateSourceHomeList(sourceId, profile, false)
                filters.edit().remove(sourceId).commit()
                withContext(Dispatchers.Main.immediate) {
                    val installed = install(input)
                    installer.restoreInstalled()
                    assertNotNull(installer.activateInstalledSource(sourceId))
                    libraryFlow = LibraryFlowController(library, layouts)
                    localBook = LocalBookFlow(application, SavedStateHandle()).also { models.put("home-local", it) }
                    imports = PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("home-imports", it) }
                    flow.open(installed)
                    flow.modern.loadHome()
                }
            }
            val initial = requireNotNull(flow.modern.home)
            val reads = requests.size
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        nav = rememberNavController()
                        val owner = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        val source = requireNotNull(installer.activePackage)
                        val list = rememberSourceHomeList(application, source, profile)
                        val scope = rememberCoroutineScope()
                        CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                            TsuyomiWindowSize(360, 800), { route, _ ->
                                if (route == Routes.SourceHome) {
                                    TsuyomiTopBar(routeTitle(route), actions = listOf(sourceHomeLayoutAction(application, source, profile, list(), scope)))
                                } else if (!destinationOwnsAppBar(route)) {
                                    TsuyomiTopBar(routeTitle(route), onNavigateUp = { nav.navigateUp() })
                                }
                            }, { _, _, _ -> },
                        )) {
                            NavHost(nav, startDestination = Routes.SourceHome,
                                enterTransition = { org.tsuyomi.core.ui.components.TsuyomiNavigationEnter },
                                exitTransition = { org.tsuyomi.core.ui.components.TsuyomiNavigationExit },
                                popEnterTransition = { androidx.compose.animation.EnterTransition.None },
                                popExitTransition = { androidx.compose.animation.ExitTransition.None }) {
                                sourceRoutes(navController = nav, owner = owner, libraryFlow = libraryFlow,
                                    readerPreferences = PortableReaderPreferences(), onReaderPreferencesChanged = {},
                                    detailChrome = { current, _, _, _, _ -> detail.set(current) },
                                    onExactChapterCompleted = { _, _, _ -> }, onRequestRemoveFromLibrary = {},
                                    localBook = localBook, publicationImports = imports, sourceHomeList = list)
                                composable("away") {}
                            }
                        }
                    } }
                }
            }
            assertLayout(false)
            val entry = composeRule.runOnIdle { nav.currentBackStackEntry }
            val toggle = composeRule.onNodeWithTag("source-home-layout")
            toggle.performClick()
            assertLayout(true)
            composeRule.runOnIdle { nav.navigate("away") }
            composeRule.runOnIdle { assertTrue(nav.popBackStack()) }
            assertLayout(true)
            toggle.performClick()
            assertLayout(false)
            composeRule.runOnIdle {
                assertSame(entry, nav.currentBackStackEntry)
                assertSame(initial, flow.modern.home)
                assertEquals(reads, requests.size)
            }
            val grid = composeRule.onNodeWithTag("source-home-v2")
            val tag = "source-home-book-${book.remoteBookId}"
            val card = composeRule.onNodeWithTag(tag)
            // One section heading precedes the catalogue; book nine starts a three-column row.
            grid.performScrollToIndex(1 + 9)
            composeRule.waitForIdle()
            var cachedReads = 0
            for (list in listOf(false, true)) {
                if (list) toggle.performClick()
                assertBookLayout(tag, "source-home-book-87410", list)
                assertEquals(list, savedList())
                assertFalse(composeRule.onNodeWithTag("source-home-book-87400").isDisplayed())
                val viewport = grid.getUnclippedBoundsInRoot()
                val bounds = card.getUnclippedBoundsInRoot()
                detail.set(null)
                card.performTouchInput { click() }
                composeRule.waitUntil(15_000) {
                    nav.currentDestination?.route == Routes.Detail &&
                        (detail.get()?.state as? SourceBookState.Content)?.value?.summary?.identity == book &&
                        detail.get()?.directoryState is SourceBookState.Content && !flow.modern.working
                }
                composeRule.onNodeWithText((detail.get().state as SourceBookState.Content).value.summary.title).assertIsDisplayed()
                if (!list) {
                    assertTrue(detailReads.isNotEmpty())
                    cachedReads = detailReads.size
                }
                pressBack()
                composeRule.waitUntil(10_000) { nav.currentBackStackEntry === entry && !flow.modern.working && card.isDisplayed() }
                composeRule.waitForIdle()
                assertEquals(initial.selectedFilters, flow.modern.home?.selectedFilters)
                assertEquals(viewport, grid.getUnclippedBoundsInRoot())
                assertEquals(bounds, card.assertIsDisplayed().assertIsEnabled().assertHasClickAction().getUnclippedBoundsInRoot())
                assertBookLayout(tag, "source-home-book-87410", list)
                assertEquals("Home return must not fetch another catalogue page", reads, requests.size)
                assertEquals("Home return and cached reopen must not reread the thread", cachedReads, detailReads.size)
            }
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            runBlocking {
                layouts.updateSourceHomeList(sourceId, profile, originalLayout)
                filters.edit().putString(sourceId, originalFilters).commit()
                withContext(Dispatchers.Main.immediate) { models.clear(); flow.close(); coverCache.clear() }
            }
        }
    }

    @Test
    fun modernStandardHomeCachedPrimaryRoundTripPreservesTopicAtRowSpacingBoundary() {
        val input = standardHomeCatalogue()
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val sourceId = "org.tsuyomi.yamibo"
        val original = preferences.getString(sourceId, null)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.INSTANT, redrawEpoch = 0L,
        )
        lateinit var flow: SourceFlowController
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        val coverCache = SourceCoverCache(context)
        var flowCreated = false
        fun <T> main(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        try {
            main {
                preferences.edit().remove(sourceId).commit()
                installed = install(input)
                installer = SourceInstallController(context, library)
                assertNotNull(installer.activateInstalledSource(sourceId))
                flow = homeFlow(input, requests) {}
                flowCreated = true
                flow.open(installed)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
            }
            val initial = requireNotNull(flow.modern.home)
            val initialPrimary = requireNotNull(flow.modern.homePrimary)
            val otherPrimary = initial.filters.first().options.first { it.value != initialPrimary }.value
            val authority = main { flow.modern.sourceReadLease(installed) }
            val session = main { requireNotNull(flow.sourceMediaSession(installed)) }
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val nav = rememberNavController()
                        val routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        NavHost(nav, startDestination = Routes.SourceHome,
                            enterTransition = { androidx.compose.animation.EnterTransition.None }, exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.SourceHome) { entry -> ModernSourceHome(routes, nav, installed, entry, list = false) }
                        }
                    } }
                }
            }
            fun selectPrimary(value: String) {
                val label = requireNotNull(flow.modern.homeNavigation).filters.first().options.single { it.value == value }.label
                composeRule.onNode(hasText(label) and hasAnyAncestor(hasTestTag("source-home-primary-tabs")))
                    .performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
                composeRule.waitUntil(conditionDescription = "Primary $value must mount its admitted catalogue", timeoutMillis = 10_000) {
                    !flow.modern.working && flow.modern.homePrimary == value && flow.modern.home != null
                }
                composeRule.waitForIdle()
                assertNull(flow.modern.failure)
            }
            // Warm the other board through the real visible control, then measure only cached returns.
            selectPrimary(otherPrimary)
            val other = requireNotNull(flow.modern.home)
            selectPrimary(initialPrimary)
            assertSame(initial, flow.modern.home)
            val before = requests.size
            assertEquals(2, before)
            val grid = composeRule.onNodeWithTag("source-home-v2")
            fun revealMenus() {
                val expand = SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)
                if (composeRule.onAllNodes(expand).fetchSemanticsNodes().isNotEmpty()) {
                    composeRule.onNode(expand).performSemanticsAction(SemanticsActions.Expand)
                }
                composeRule.waitForIdle()
                composeRule.onNodeWithTag("source-home-primary-tabs").assertIsDisplayed()
                composeRule.onNodeWithTag("source-home-v2-filter-type").assertIsDisplayed()
            }
            revealMenus()
            // One section heading precedes the three-column catalogue. Start with its third book row.
            grid.performScrollToIndex(1 + 6)
            composeRule.waitForIdle()
            val rowAbove = composeRule.onNodeWithTag("source-home-book-87406").getUnclippedBoundsInRoot()
            val nextRow = composeRule.onNodeWithTag("source-home-book-87409").getUnclippedBoundsInRoot()
            val gap = nextRow.top - rowAbove.bottom
            // Align the retained topic first, then move backwards only within the measured gap.
            // A short reverse scroll avoids inferring a full-card animation's final geometry.
            grid.performScrollToIndex(1 + 9)
            composeRule.waitForIdle()
            revealMenus()
            val viewport = grid.getUnclippedBoundsInRoot()
            val alignedTopic = composeRule.onNodeWithTag("source-home-book-87409").getUnclippedBoundsInRoot()
            val leadingPadding = alignedTopic.top - viewport.top
            assertTrue("The aligned row must reveal the grid's leading content padding: viewport=$viewport, topic=$alignedTopic",
                leadingPadding >= 0.dp)
            assertTrue("The real row gap must leave room beyond content padding: gap=$gap, padding=$leadingPadding",
                gap > leadingPadding)
            // Its final leading offset is (gap + padding) / 2, requiring a NEGATIVE saved scroll offset.
            val boundaryInset = (gap - leadingPadding) / 2f
            val density = grid.fetchSemanticsNode().layoutInfo.density
            val scroll = with(density) { -boundaryInset.toPx() }
            val expectedLeading = with(density) { (leadingPadding + boundaryInset).toPx() }
            grid.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, scroll)) }
            revealMenus()
            var observedGeometry = "No post-scroll layout observed"
            try {
                composeRule.waitUntil(conditionDescription = "The short reverse scroll must reach the measured row-gap boundary", timeoutMillis = 10_000) {
                    val actualViewport = grid.getUnclippedBoundsInRoot()
                    val actualTopic = composeRule.onNodeWithTag("source-home-book-87409").getUnclippedBoundsInRoot()
                    val actualLeading = with(density) { (actualTopic.top - actualViewport.top).toPx() }
                    observedGeometry = "viewport=$actualViewport, topic=$actualTopic, leadingPx=$actualLeading, expectedLeadingPx=$expectedLeading, scrollPx=$scroll, gap=$gap, padding=$leadingPadding"
                    kotlin.math.abs(actualLeading - expectedLeading) <= 1f
                }
            } catch (failure: Throwable) {
                failure.addSuppressed(AssertionError(observedGeometry))
                throw failure
            }
            fun visibleTopics(): List<String> {
                val bounds = grid.getUnclippedBoundsInRoot()
                return composeRule.onAllNodes(SemanticsMatcher("Source catalogue book identity") { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("source-home-book-") == true
                } and hasAnyAncestor(hasTestTag("source-home-v2"))).fetchSemanticsNodes()
                    .map { node ->
                        val tag = node.config[SemanticsProperties.TestTag]
                        tag to composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
                    }
                    .filter { (_, item) ->
                        item.right > item.left && item.bottom > item.top && item.top < bounds.bottom && item.bottom > bounds.top
                    }
                    .sortedWith(compareBy({ it.second.top }, { it.second.left }))
                    .map { it.first }
            }
            val originalTopics = visibleTopics()
            assertEquals("The preceding row must be outside the viewport, not merely scrolled within its cards: $observedGeometry; topics=$originalTopics",
                "source-home-book-87409", originalTopics.first())
            val topic = composeRule.onNodeWithTag(originalTopics.first()).assertIsDisplayed()
            val openingViewport = grid.getUnclippedBoundsInRoot()
            val openingTopic = topic.getUnclippedBoundsInRoot()
            val openingOffset = with(density) { (openingTopic.top - openingViewport.top).toPx() }
            assertTrue("The next semantic row must start beyond leading padding but inside the measured gap",
                openingTopic.top > openingViewport.top + leadingPadding && openingTopic.top < openingViewport.top + gap)
            composeRule.waitForIdle()
            assertEquals("Capture two settled semantic viewports before leaving the board", originalTopics, visibleTopics())

            selectPrimary(otherPrimary)
            assertSame(other, flow.modern.home)
            selectPrimary(initialPrimary)
            assertSame(initial, flow.modern.home)
            assertEquals("Both measured primary transitions must be cache-only", before, requests.size)
            assertEquals(initial.selectedFilters, requireNotNull(flow.modern.home).selectedFilters)
            assertEquals("A cached primary return must not advance to the next three-column row",
                originalTopics.first(), visibleTopics().first())
            val restoredTopic = composeRule.onNodeWithTag(originalTopics.first()).assertIsDisplayed().getUnclippedBoundsInRoot()
            val restoredViewport = grid.getUnclippedBoundsInRoot()
            assertEquals("Restore the chosen topic's viewport position, including a leading gap", openingOffset,
                with(density) { (restoredTopic.top - restoredViewport.top).toPx() }, 1f)
            main { authority.admit(); assertSame(session, flow.sourceMediaSession(installed)) }
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { try { if (flowCreated) flow.close() } finally { coverCache.clear() } }
            preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
        }
    }

    @Test
    fun modernStandardHomeNearEndAppendsOnceAndRetriesExactCursorWithoutRestoreReads() {
        val external = externalProvider(needHome = true)
        val wire = JSONObject(requireNotNull(external.home).toString(Charsets.UTF_8))
        val variables = wire.getJSONObject("board49").getJSONObject("Variables")
        val template = variables.getJSONArray("forum_threadlist").getJSONObject(0).toString()
        variables.put("tpp", "24")
        variables.getJSONObject("forum").put("threads", "47")
        variables.put("forum_threadlist", JSONArray().apply {
            repeat(24) { index -> put(JSONObject(template).put("tid", (87400 + index).toString())
                .put("subject", "Automatic catalogue ${index.toString().padStart(2, '0')}")) }
        })
        val input = external.copy(home = wire.toString().toByteArray(Charsets.UTF_8))
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val sourceId = "org.tsuyomi.yamibo"
        val original = preferences.getString(sourceId, null)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val listMode = androidx.compose.runtime.mutableStateOf(true)
        val rejectAppend = java.util.concurrent.atomic.AtomicBoolean(true)
        val unfilteredAppend = CompletableDeferred<Unit>()
        val releaseAppend = CompletableDeferred<Unit>()
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.INSTANT, redrawEpoch = 0L,
        )
        lateinit var flow: SourceFlowController
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        val coverCache = SourceCoverCache(context)
        var flowCreated = false
        fun <T> main(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        fun revealMenus() {
            val expand = SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)
            if (composeRule.onAllNodes(expand).fetchSemanticsNodes().isNotEmpty())
                composeRule.onNode(expand).performSemanticsAction(SemanticsActions.Expand)
            composeRule.waitForIdle()
        }
        fun selectPrimary(value: String) {
            revealMenus()
            val label = requireNotNull(flow.modern.homeNavigation).filters.first().options.single { it.value == value }.label
            composeRule.onNode(hasText(label) and hasAnyAncestor(hasTestTag("source-home-primary-tabs")))
                .performScrollTo().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == value && flow.modern.home != null }
            composeRule.waitForIdle()
        }
        fun visibleTopic(): Pair<String, androidx.compose.ui.unit.Dp> {
            val viewport = composeRule.onNodeWithTag("source-home-v2").getUnclippedBoundsInRoot()
            return composeRule.onAllNodes(SemanticsMatcher("Source catalogue book identity") { node ->
                node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("source-home-book-") == true
            } and hasAnyAncestor(hasTestTag("source-home-v2"))).fetchSemanticsNodes().map { node ->
                val tag = node.config[SemanticsProperties.TestTag]
                tag to composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            }.filter { (_, bounds) -> bounds.bottom > viewport.top && bounds.top < viewport.bottom }
                .minBy { it.second.top }.let { (tag, bounds) -> tag to (bounds.top - viewport.top) }
        }
        try {
            main {
                preferences.edit().remove(sourceId).commit()
                installed = install(input)
                installer = SourceInstallController(context, library)
                assertNotNull(installer.activateInstalledSource(sourceId))
                flow = homeFlow(input, requests) {
                    val params = query(requests.last().url)
                    if (params["page"] == "2") {
                        if (rejectAppend.get()) throw java.io.IOException("Controlled append failure")
                        if (params["typeid"] == null) {
                            unfilteredAppend.complete(Unit)
                            releaseAppend.await()
                        }
                    }
                }
                flowCreated = true
                flow.open(installed)
                flow.modern.loadHome(selected = mapOf("board" to "49", "type" to "119"))
                assertNull(flow.modern.failure)
            }
            val initial = requireNotNull(flow.modern.home)
            val before = requests.size
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val nav = rememberNavController()
                        val routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        NavHost(nav, startDestination = Routes.SourceHome,
                            enterTransition = { androidx.compose.animation.EnterTransition.None }, exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.SourceHome) { entry -> ModernSourceHome(routes, nav, installed, entry, list = listMode.value) }
                        }
                    } }
                }
            }
            composeRule.waitForIdle()
            assertEquals("Mounting an admitted cache is not continuation authority", before, requests.size)
            composeRule.onNodeWithText(context.getString(R.string.modern_source_next)).assertDoesNotExist()
            val grid = composeRule.onNodeWithTag("source-home-v2")
            grid.performScrollToIndex(21)
            grid.performTouchInput { swipeUp() }
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.failure != null }
            composeRule.waitForIdle()
            // One logical append includes the gateway's single transient retry of the same GET.
            val failedReads = before + 2
            assertEquals(failedReads, requests.size)
            assertEquals(requests[before].url, requests[before + 1].url)
            assertSame(initial, flow.modern.home)
            assertTrue(flow.modern.homeAppendFailure)
            grid.performTouchInput { swipeUp() }
            composeRule.waitForIdle()
            assertEquals("Forward gestures never automatically retry an append failure", failedReads, requests.size)
            val retry = context.getString(org.tsuyomi.core.ui.R.string.coreui_retry)
            grid.performScrollToNode(hasText(retry))
            rejectAppend.set(false)
            composeRule.onNodeWithText(retry).assertIsDisplayed().assertIsEnabled().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home !== initial }
            composeRule.waitForIdle()
            assertNull(flow.modern.failure)
            val appended = requireNotNull(flow.modern.home)
            assertEquals(48, appended.sections.sumOf { it.items.size })
            assertFalse("The filtered second page still has an opaque continuation", appended.complete)
            assertNotNull(appended.nextCursor)
            assertEquals(failedReads + 1, requests.size)
            assertEquals(requests[before].url, requests.last().url)
            assertEquals(mapOf("fid" to "49", "typeid" to "119", "page" to "2"),
                query(requests.last().url).filterKeys { it in setOf("fid", "typeid", "page") })
            revealMenus()
            val retained = visibleTopic()
            selectPrimary("55")
            val cachedCount = requests.size
            assertEquals(failedReads + 2, cachedCount)
            selectPrimary("49")
            assertSame(appended, flow.modern.home)
            assertEquals("A near-end cached restoration must not fetch page three", cachedCount, requests.size)
            val restored = visibleTopic()
            assertEquals(retained.first, restored.first)
            assertTrue("Cached return preserves the semantic topic offset", kotlin.math.abs((retained.second - restored.second).value) <= 1f)
            composeRule.runOnIdle { listMode.value = false }
            composeRule.waitForIdle()
            assertEquals("Reflow/restoration and a new cursor are not forward progress", cachedCount, requests.size)
            composeRule.onNodeWithText(context.getString(R.string.modern_source_next)).assertDoesNotExist()
            // The unfiltered second page is terminal: exercise a successful automatic request too.
            val beforeSuccess = requests.size
            main { flow.modern.loadHome(selected = mapOf("board" to "49", "type" to "all")) }
            composeRule.waitForIdle()
            assertEquals(beforeSuccess + 1, requests.size)
            grid.performScrollToIndex(21)
            grid.performTouchInput { swipeUp() }
            composeRule.waitUntil(10_000) { unfilteredAppend.isCompleted }
            composeRule.runOnIdle { listMode.value = true }
            grid.performScrollToIndex(21)
            assertBookLayout("source-home-book-87420", "source-home-book-87421", list = true)
            assertTrue("A layout change must keep the original request live", flow.modern.homeAppending)
            releaseAppend.complete(Unit)
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home?.complete == true }
            composeRule.waitForIdle()
            assertNull(flow.modern.failure)
            assertEquals(47, requireNotNull(flow.modern.home).sections.sumOf { it.items.size })
            assertEquals(beforeSuccess + 2, requests.size)
            grid.performScrollToIndex(46)
            grid.performTouchInput { swipeUp() }
            composeRule.waitForIdle()
            assertEquals("A complete traversal never requests another source page", beforeSuccess + 2, requests.size)
        } finally {
            releaseAppend.complete(Unit)
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { try { if (flowCreated) flow.close() } finally { coverCache.clear() } }
            preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
        }
    }

    @Test
    fun modernHomeSwitchRestoresBothLayoutsAndSerializesAResumedThirdPage() = interruptedAppend(HomeReturn.SWITCH)

    @Test
    fun modernHomeResumesInterruptedThirdPageAfterBrowseAndAnotherSource() = interruptedAppend(HomeReturn.OTHER)

    @Test
    fun modernHomeSameSourceReentryKeepsOneSwipeWhileThirdPageExits() = interruptedAppend(HomeReturn.SAME)

    @Test
    fun modernHomeBackDuringRetryPreservesThirdPageForSameSourceReentry() = interruptedAppend(HomeReturn.RETRY)

    private enum class HomeReturn { SWITCH, OTHER, SAME, RETRY }

    private fun interruptedAppend(path: HomeReturn) {
        val input = standardHomeCatalogue()
        val installer = SourceInstallController(context, library)
        val sourceId = "org.tsuyomi.yamibo"
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val original = preferences.getString(sourceId, null)
        val coverCache = SourceCoverCache(context)
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val active = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        val rejectThird = java.util.concurrent.atomic.AtomicBoolean(path == HomeReturn.RETRY)
        val wire = FixtureTransport { request ->
            val concurrent = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, concurrent) }
            try {
                requests += request
                val third = query(request.url)["page"] == "3"
                if (third && rejectThird.get()) throw java.io.IOException("Controlled third page failure")
                val blocked = third && entered.complete(Unit)
                if (blocked) withContext(kotlinx.coroutines.NonCancellable) { withTimeout(30_000) { release.await() } }
                val response = homeWire(input, request)
                if (blocked) response.getJSONObject("Variables").getJSONArray("forum_threadlist").getJSONObject(0)
                    .put("tid", "99999")
                HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "application/json; charset=utf-8"),
                    response.toString().toByteArray(Charsets.UTF_8))
            } finally { active.decrementAndGet() }
        }
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val list = androidx.compose.runtime.mutableStateOf(false)
        val covers = androidx.compose.runtime.mutableStateOf(org.tsuyomi.shared.model.CoverCardPresentation.STANDARD)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.INSTANT, redrawEpoch = 0L,
        )
        lateinit var nav: NavHostController
        lateinit var routes: SourceRouteOwner
        lateinit var installed: VerifiedHxpPackage
        lateinit var other: String
        lateinit var flow: SourceFlowController
        var opened = false
        fun <T> main(block: suspend () -> T) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        fun switch(target: String) {
            main { assertEquals(SourceHomeSwitchResult.OPENED_HOME, routes.switchSourceHome(target)) }
            composeRule.waitForIdle()
        }
        val selection = mapOf("board" to "49", "type" to "119")
        try {
            main {
                installed = install(input)
                installer.restoreInstalled()
                other = installSignedSwitchOverlay(installer, "source-switch-home").manifest.sourceId.value
                assertNotNull(installer.activateInstalledSource(sourceId))
                flow = homeController(wire, other)
                opened = true
                flow.open(installed)
                flow.modern.loadHome(selected = mapOf("board" to "55", "type" to "120"))
                flow.modern.loadHome(selected = selection)
                flow.modern.loadHome(append = true)
                assertNull(flow.modern.failure)
            }
            val committed = requireNotNull(flow.modern.home)
            assertEquals(48, committed.sections.sumOf { it.items.size })
            val oldLease = main { flow.modern.sourceReadLease(installed) }
            val session = main { requireNotNull(flow.sourceMediaSession(installed)) }
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        nav = rememberNavController()
                        routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        NavHost(nav, startDestination = Routes.Browse,
                            enterTransition = { androidx.compose.animation.EnterTransition.None },
                            exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.Browse) {}
                            composable(Routes.SourceHome) { entry ->
                                if (installer.activePackage?.manifest?.sourceId?.value == sourceId) {
                                    org.tsuyomi.core.ui.components.CoverCardPresentationProvider(covers.value) {
                                        ModernSourceHome(routes, nav, installed, entry, list.value)
                                    }
                                }
                            }
                        }
                    } }
                }
            }
            composeRule.waitForIdle()
            main { routes.navigateToSourceHome() }
            composeRule.waitForIdle()
            val grid = composeRule.onNodeWithTag("source-home-v2")
            // Page two starts at 86422. Choose an item at the start of a grid row.
            val topic = composeRule.onNodeWithTag("source-home-book-86425")
            for (asList in listOf(false, true)) {
                composeRule.runOnIdle { list.value = asList }
                grid.performScrollToIndex(1 + 27)
                if (asList) {
                    // Move backwards so the chrome stays fully expanded. The row itself, not
                    // the header, must be displaced from the aligned position.
                    val aligned = topic.getUnclippedBoundsInRoot().top
                    grid.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, -6f)) }
                    composeRule.waitForIdle()
                    assertTrue(topic.getUnclippedBoundsInRoot().top > aligned)
                }
                composeRule.waitForIdle()
                val before = topic.assertIsDisplayed().getUnclippedBoundsInRoot()
                val entry = composeRule.runOnIdle { nav.currentBackStackEntry }
                switch(other)
                assertNull(flow.modern.home)
                if (asList) {
                    composeRule.runOnIdle {
                        covers.value = org.tsuyomi.shared.model.CoverCardPresentation.WIDE
                        assertTrue(nav.popBackStack())
                    }
                    composeRule.waitForIdle()
                    main {
                        assertNotNull(installer.activateInstalledSource(sourceId))
                        routes.navigateToSourceHome()
                    }
                    composeRule.waitForIdle()
                    assertNotSame(entry, nav.currentBackStackEntry)
                } else {
                    switch(sourceId)
                    assertSame(entry, nav.currentBackStackEntry)
                }
                assertEquals("49", flow.modern.homePrimary)
                assertEquals(committed, flow.modern.home)
                assertEquals(before, topic.assertIsDisplayed().assertHasClickAction().getUnclippedBoundsInRoot())
                assertEquals("Restoring either layout must not advance the cursor", 3, requests.size)
            }
            main {
                assertSame(session, flow.sourceMediaSession(installed))
                assertTrue("New visit must retire old operations on the retained client",
                    runCatching { oldLease.admit() }.exceptionOrNull() is CancellationException)
                flow.modern.sourceReadLease(installed).admit()
                flow.modern.selectHomePrimary("55")
                assertEquals("120", flow.modern.home?.selectedFilters?.get("type"))
                flow.modern.selectHomePrimary("49")
                assertEquals(committed, flow.modern.home)
                flow.modern.appendHomeIfCurrent(committed, "departed-viewport")
            }
            composeRule.waitForIdle()
            assertEquals(3, requests.size)
            fun firstTopic(): String {
                val viewport = grid.fetchSemanticsNode().boundsInRoot
                val nodes = composeRule.onAllNodes(SemanticsMatcher("home topic") { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("source-home-book-") == true
                }).fetchSemanticsNodes()
                return nodes.filter { !it.boundsInRoot.isEmpty && it.boundsInRoot.overlaps(viewport) }
                    .minWith(compareBy({ it.boundsInRoot.top }, { it.boundsInRoot.left }))
                    .config[SemanticsProperties.TestTag].removePrefix("source-home-book-")
            }
            grid.performScrollToIndex(47)
            composeRule.waitForIdle()
            val beforeAppend = firstTopic()
            composeRule.runOnIdle { list.value = false }
            composeRule.waitForIdle()
            val gridFirst = firstTopic()
            assertEquals(composeRule.onNodeWithTag("source-home-book-$gridFirst").getUnclippedBoundsInRoot().top,
                composeRule.onNodeWithTag("source-home-book-$beforeAppend").getUnclippedBoundsInRoot().top)
            grid.performTouchInput { swipeUp() }
            if (path == HomeReturn.RETRY) {
                composeRule.waitUntil(10_000) { !flow.modern.working && flow.modern.homeAppendFailure }
                val retry = context.getString(org.tsuyomi.core.ui.R.string.coreui_retry)
                grid.performScrollToNode(hasText(retry))
                assertEquals("One failed GET and its transient retry", 5, requests.size)
                rejectThird.set(false)
                composeRule.onNodeWithText(retry).assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
            }
            composeRule.waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
            composeRule.waitForIdle()
            val blockedCount = if (path == HomeReturn.RETRY) 6 else 4
            assertEquals(blockedCount, requests.size)
            if (path != HomeReturn.RETRY) assertEquals("The loading footer must not push the first row back", gridFirst, firstTopic())
            if (path != HomeReturn.SWITCH) {
                fun backToBrowse() {
                    if (path == HomeReturn.OTHER) composeRule.runOnIdle { assertTrue(nav.popBackStack()) } else pressBack()
                    composeRule.waitForIdle()
                    assertEquals(Routes.Browse, nav.currentDestination?.route)
                    grid.assertDoesNotExist()
                }
                fun openFromBrowse(id: String) {
                    main {
                        assertNotNull(installer.activateInstalledSource(id))
                        routes.navigateToSourceHome()
                        assertEquals(id, flow.operationPackage?.manifest?.sourceId?.value)
                        assertEquals(Routes.SourceHome, nav.currentDestination?.route)
                    }
                    composeRule.waitForIdle()
                }
                backToBrowse()
                if (path != HomeReturn.SAME) {
                    // Let cancellation finish before parking or retry reentry to expose a revoked cursor.
                    release.complete(Unit)
                    composeRule.waitUntil(10_000) { !flow.modern.working && active.get() == 0 }
                    assertEquals(committed, flow.modern.home)
                }
                if (path == HomeReturn.OTHER) {
                    openFromBrowse(other)
                    backToBrowse()
                }
                openFromBrowse(sourceId)
            } else {
                switch(other)
                switch(sourceId)
            }
            assertEquals(committed, flow.modern.home)
            val busyOnReturn = flow.modern.working
            assertNull(flow.modern.failure)
            assertEquals(blockedCount, requests.size)
            val lastCommitted = committed.sections.last().items.last().summary.identity.remoteBookId
            composeRule.onNodeWithTag("source-home-book-$lastCommitted").assertIsDisplayed()
            grid.performTouchInput { swipeUp() }
            if (!release.isCompleted) {
                composeRule.waitUntil(10_000) { flow.modern.homeAppending }
                assertEquals(1, active.get())
                assertEquals("A new gesture waits for the retiring physical request", blockedCount, requests.size)
                release.complete(Unit)
            }
            composeRule.waitUntil(10_000) { requests.size > blockedCount || flow.modern.failure != null }
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working }
            composeRule.waitForIdle()
            assertNull(flow.modern.failure)
            assertEquals(1, peak.get())
            assertFalse("Reentry alone must not claim the cursor", busyOnReturn)
            assertEquals("Exactly one fresh page three", blockedCount + 1, requests.size)
            val terminal = requireNotNull(flow.modern.home)
            val books = terminal.sections.flatMap { it.items }.map { it.summary.identity.remoteBookId }
            assertEquals(72, books.size)
            assertTrue("Only the new third page may publish", "86500" in books && "99999" !in books)
            assertTrue(terminal.complete)
            switch(other)
            switch(sourceId)
            assertEquals(terminal, flow.modern.home)
            composeRule.runOnIdle { list.value = true }
            grid.performScrollToIndex(70)
            grid.performTouchInput { swipeUp() }
            composeRule.waitForIdle()
            val last = composeRule.onNodeWithTag("source-home-book-${books.last()}")
            last.assertIsDisplayed().assertHasClickAction()
            // A short tail may not fill a grid viewport. It still owns the first row after reflow.
            val retained = firstTopic()
            composeRule.runOnIdle { list.value = false }
            composeRule.waitForIdle()
            last.assertIsDisplayed().assertHasClickAction()
            assertEquals(composeRule.onNodeWithTag("source-home-book-${firstTopic()}").getUnclippedBoundsInRoot().top,
                composeRule.onNodeWithTag("source-home-book-$retained").getUnclippedBoundsInRoot().top)
            composeRule.runOnIdle { list.value = true }
            composeRule.waitForIdle()
            assertEquals(retained, firstTopic())
            assertEquals(listOf("55:120:1", "49:119:1", "49:119:2") + List(blockedCount - 2) { "49:119:3" }, requests.map {
                val parameters = query(it.url)
                listOf("fid", "typeid", "page").joinToString(":") { key -> parameters.getValue(key) }
            })
            assertTrue(requests.drop(3).all { it.url == requests[3].url })
            assertEquals(selection, terminal.selectedFilters)
        } finally {
            release.complete(Unit)
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { try { if (opened) flow.close() } finally { coverCache.clear() } }
            preferences.edit().putString(sourceId, original).commit()
        }
    }

    @Test
    fun modernHomeAutomaticAppendFencesInFlightRetiredQueryAndDuplicateOnlyPage() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val sourceId = installed.manifest.sourceId.value
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val original = preferences.getString(sourceId, null)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var blockNext = false
            val flow = homeFlow(input, requests) {
                if (blockNext) {
                    blockNext = false
                    entered.complete(Unit)
                    withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                }
            }
            try {
                preferences.edit().remove(sourceId).commit()
                flow.open(installed)
                flow.modern.loadHome(selected = mapOf("board" to "49", "type" to "119"))
                flow.modern.selectHomePrimary("55")
                val cachedReplacement = requireNotNull(flow.modern.home)
                flow.modern.selectHomePrimary("49")
                val initial = requireNotNull(flow.modern.home)
                val before = requests.size
                blockNext = true
                val pending = async { flow.modern.appendHomeIfCurrent(initial, "automatic-home-owner") }
                withTimeout(10_000) { entered.await() }
                flow.modern.appendHomeIfCurrent(initial, "automatic-home-owner")
                assertEquals(before + 1, requests.size)
                assertTrue("A duplicate viewport must not cancel the in-flight cursor", pending.isActive && flow.modern.working)
                flow.modern.selectHomePrimary("55")
                val replacement = requireNotNull(flow.modern.home)
                assertEquals("55", replacement.selectedFilters["board"])
                assertSame(cachedReplacement, replacement)
                val replacedCount = requests.size
                flow.modern.appendHomeIfCurrent(initial, "automatic-home-owner")
                assertEquals("A retired query callback must not fetch or replace the current board", replacedCount, requests.size)
                flow.modern.selectHomePrimary("49")
                assertSame(initial, flow.modern.home)
                withTimeout(5_000) { flow.modern.appendHomeIfCurrent(initial, "rapid-return") }
                assertEquals("cursor-expired", flow.modern.failure)
                assertEquals("Do not queue a consumed cursor behind the old response", replacedCount, requests.size)
                flow.modern.selectHomePrimary("55")
                release.complete(Unit)
                withTimeout(10_000) { pending.join() }
                assertSame("A suspended old response cannot publish into the new query", replacement, flow.modern.home)
                assertNull(flow.modern.failure)
                flow.modern.selectHomePrimary("49")
                assertSame(initial, flow.modern.home)
                flow.modern.appendHomeIfCurrent(initial, "automatic-home-owner")
                assertEquals("cursor-expired", flow.modern.failure)
                assertEquals("A consumed retired traversal requires explicit refresh, not a replacement GET", replacedCount, requests.size)
            } finally {
                release.complete(Unit)
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
            val duplicateRequests = CopyOnWriteArrayList<HostHttpRequest>()
            val duplicateFlow = homeFlow(input, duplicateRequests, repeatHomeItems = true) {}
            try {
                preferences.edit().remove(sourceId).commit()
                duplicateFlow.open(installed)
                duplicateFlow.modern.loadHome(selected = mapOf("board" to "49", "type" to "119"))
                val initial = requireNotNull(duplicateFlow.modern.home)
                val before = duplicateRequests.size
                duplicateFlow.modern.appendHomeIfCurrent(initial, "duplicate-home-owner")
                assertEquals(before + 1, duplicateRequests.size)
                assertEquals("incomplete", duplicateFlow.modern.failure)
                assertSame("Duplicate-only data must not claim successful catalog progress", initial, duplicateFlow.modern.home)
                assertFalse(duplicateFlow.modern.homeAppendFailure)
                duplicateFlow.modern.appendHomeIfCurrent(initial, "duplicate-home-owner")
                assertEquals("An incomplete traversal never advances into another duplicate page", before + 1, duplicateRequests.size)
                duplicateFlow.modern.loadHome(selected = initial.selectedFilters)
                assertNull(duplicateFlow.modern.failure)
                assertEquals("1", query(duplicateRequests.last().url)["page"])
            } finally {
                duplicateFlow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }

    @Test
    fun modernStandardHomeCollapsedRowPublishesTwoConsecutiveChangedSelections() {
        val external = externalProvider(needHome = true)
        val homeWire = JSONObject(requireNotNull(external.home).toString(Charsets.UTF_8))
        val variables = homeWire.getJSONObject("board49").getJSONObject("Variables")
        val template = variables.getJSONArray("forum_threadlist").getJSONObject(0).toString()
        // A full physical page lets the real producer publish both default and filtered reads.
        variables.put("tpp", "2")
        variables.getJSONObject("forum").put("threads", "6")
        variables.put("forum_threadlist", JSONArray().apply {
            repeat(2) { index ->
                put(JSONObject(template).put("tid", (87200 + index).toString())
                    .put("subject", "Consecutive row catalogue $index"))
            }
        })
        val input = external.copy(home = homeWire.toString().toByteArray(Charsets.UTF_8))
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val sourceId = "org.tsuyomi.yamibo"
        val original = preferences.getString(sourceId, null)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        lateinit var flow: SourceFlowController
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        val coverCache = SourceCoverCache(context)
        var flowCreated = false
        fun <T> main(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        try {
            main {
                preferences.edit().remove(sourceId).commit()
                installed = install(input)
                installer = SourceInstallController(context, library)
                assertNotNull(installer.activateInstalledSource(sourceId))
                flow = homeFlow(input, requests) {}
                flowCreated = true
                flow.open(installed)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
            }
            val initial = requireNotNull(flow.modern.home)
            val primary = initial.filters.first()
            val initialPrimary = flow.modern.homePrimary
            val board = initial.selectedFilters[primary.id] ?: primary.defaultValue
            val filter = initial.filters.single { it.id == "type" }
            val initialValue = initial.selectedFilters[filter.id] ?: filter.defaultValue
            val initialOption = filter.options.single { it.value == initialValue }
            val changedOption = filter.options.first { it.value != initialValue }
            val advertisedOrder = filter.options.map { it.value }
            val authority = main { flow.modern.sourceReadLease(installed) }
            val session = main { requireNotNull(flow.sourceMediaSession(installed)) }
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val nav = rememberNavController()
                        val routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        NavHost(nav, startDestination = Routes.SourceHome,
                            enterTransition = { androidx.compose.animation.EnterTransition.None }, exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.SourceHome) { entry -> ModernSourceHome(routes, nav, installed, entry, list = false) }
                        }
                    } }
                }
            }
            val rowTag = "source-home-v2-filter-${filter.id}"
            fun rowOption(label: String) = composeRule.onNode(hasText(label) and hasAnyAncestor(hasTestTag(rowTag)))
            rowOption(initialOption.label).assertIsDisplayed().assertIsSelected()
            val before = requests.size
            assertEquals(1, before)
            var previous = initial
            for ((index, option) in listOf(changedOption, initialOption).withIndex()) {
                composeRule.onNodeWithTag("filter-capsule-panel").assertDoesNotExist()
                rowOption(option.label).performScrollTo().assertIsDisplayed().assertIsEnabled().assertIsNotSelected().performClick()
                // Keep the persistent row mounted; v2's advancing wait drives its queued launch.
                // Reopening a panel would create fresh callbacks and miss the retained-reference bug.
                composeRule.waitUntil(conditionDescription = "Collapsed-row selection ${index + 1} must publish its new source catalogue", timeoutMillis = 10_000) {
                    val page = flow.modern.home
                    !flow.modern.working && page != null && page !== previous &&
                        (page.selectedFilters[filter.id] ?: page.filters.single { it.id == filter.id }.defaultValue) == option.value
                }
                assertNull(flow.modern.failure)
                val published = requireNotNull(flow.modern.home)
                assertNotSame(previous, published)
                assertEquals(sourceId, published.sourceId)
                assertEquals(initialPrimary, flow.modern.homePrimary)
                val publishedFilter = published.filters.single { it.id == filter.id }
                assertEquals("Unchanged advertised options must not preserve an obsolete callback", advertisedOrder,
                    publishedFilter.options.map { it.value })
                assertEquals(option.value, published.selectedFilters[filter.id] ?: publishedFilter.defaultValue)
                assertEquals(before + index + 1, requests.size)
                val request = requests.last()
                val selectedQuery = query(request.url)
                assertEquals(NetworkMethod.GET, request.method)
                assertEquals("bbs.yamibo.com", request.url.host)
                assertEquals("forumdisplay", selectedQuery["module"])
                assertEquals(board, selectedQuery["fid"])
                assertEquals(if (option.value == filter.defaultValue) null else option.value, selectedQuery["typeid"])
                assertEquals("1", selectedQuery["page"])
                val items = published.sections.single().items
                assertEquals(listOf("87200", "87201"), items.map { it.summary.identity.remoteBookId })
                assertEquals(listOf("Consecutive row catalogue 0", "Consecutive row catalogue 1"), items.map { it.summary.title })
                assertTrue(items.all { it.summary.identity.sourceId == sourceId && it.thread?.boardId == board })
                composeRule.onNodeWithTag("source-home-book-87200").assertIsDisplayed()
                rowOption(option.label).assertIsDisplayed().assertIsSelected()
                composeRule.onNodeWithTag("filter-capsule-panel").assertDoesNotExist()
                assertEquals(published.selectedFilters, JSONObject(requireNotNull(preferences.getString(sourceId, null))).let { saved ->
                    saved.keys().asSequence().associateWith { saved.getString(it) }
                })
                main { authority.admit(); assertSame(session, flow.sourceMediaSession(installed)) }
                previous = published
            }
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { try { if (flowCreated) flow.close() } finally { coverCache.clear() } }
            preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun modernEinkHomeFilterPublishesDelayedCatalogueAfterOverlayRemoval() {
        val external = externalProvider(needHome = true)
        val homeWire = JSONObject(requireNotNull(external.home).toString(Charsets.UTF_8))
        val variables = homeWire.getJSONObject("board49").getJSONObject("Variables")
        val template = variables.getJSONArray("forum_threadlist").getJSONObject(0).toString()
        // Keep the filtered response full and non-final, as required by the unchanged producer.
        variables.put("tpp", "2")
        variables.getJSONObject("forum").put("threads", "6")
        variables.put("forum_threadlist", JSONArray().apply {
            repeat(2) { index ->
                put(JSONObject(template).put("tid", (87100 + index).toString())
                    .put("subject", "Delayed filter catalogue $index"))
            }
        })
        val input = external.copy(home = homeWire.toString().toByteArray(Charsets.UTF_8))
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val sourceId = "org.tsuyomi.yamibo"
        val original = preferences.getString(sourceId, null)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK),
            effectiveProfile = DisplayProfile.EINK, decisionReason = DisplayDecisionReason.MANUAL_EINK,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.INSTANT, redrawEpoch = 0L,
        )
        lateinit var flow: SourceFlowController
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        val coverCache = SourceCoverCache(context)
        var flowCreated = false
        fun <T> main(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        try {
            main {
                preferences.edit().remove(sourceId).commit()
                installed = install(input)
                installer = SourceInstallController(context, library)
                assertNotNull(installer.activateInstalledSource(sourceId))
                flow = homeFlow(input, requests) {
                    if (query(requests.last().url)["typeid"] == "119") {
                        entered.complete(Unit)
                        withTimeout(10_000) { release.await() }
                    }
                }
                flowCreated = true
                flow.open(installed)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
            }
            val initial = requireNotNull(flow.modern.home)
            val initialPrimary = flow.modern.homePrimary
            val filter = initial.filters.single { it.id == "type" }
            val option = filter.options.single { it.value == "119" }
            assertNotEquals(initial.selectedFilters[filter.id], option.value)
            val authority = main { flow.modern.sourceReadLease(installed) }
            val session = main { requireNotNull(flow.sourceMediaSession(installed)) }
            val policy = main { library.sourceRemotePolicy(sourceId) }
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val nav = rememberNavController()
                        val routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        NavHost(nav, startDestination = Routes.SourceHome,
                            enterTransition = { androidx.compose.animation.EnterTransition.None }, exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.SourceHome) { entry -> ModernSourceHome(routes, nav, installed, entry, list = false) }
                        }
                    } }
                }
            }
            assertEquals(1, requests.size)
            composeRule.onNodeWithTag("source-home-toggle-filters").assertIsDisplayed().performClick()
            composeRule.onNodeWithTag("source-home-eink-filter-panel").assertIsDisplayed()
            val choice = composeRule.onNodeWithTag("source-home-filter-choice-${filter.id}-${option.value}")
                .assertIsDisplayed().assertIsEnabled().assertIsNotSelected()
            assertEquals("Opening the native overlay must not read the source", 1, requests.size)
            // v2 queues scope launches on StandardTestDispatcher. Drain current-time continuations
            // without producing the recomposition frame that disposes the overlay's child scope.
            composeRule.mainClock.autoAdvance = false
            try {
                choice.performClick()
                composeRule.waitUntil(conditionDescription = "EINK filter transport entry before overlay disposal", timeoutMillis = 10_000) {
                    composeRule.mainClock.scheduler.runCurrent()
                    entered.isCompleted
                }
            } finally {
                composeRule.mainClock.autoAdvance = true
            }
            composeRule.onNodeWithTag("source-home-eink-filter-panel").assertDoesNotExist()
            assertFalse("The physical response is still held after overlay removal", release.isCompleted)
            assertSame("A held response cannot publish a new catalogue", initial, flow.modern.home)
            assertEquals(2, requests.size)
            val selectedQuery = query(requests.last().url)
            assertEquals("forumdisplay", selectedQuery["module"])
            assertEquals("49", selectedQuery["fid"])
            assertEquals(option.value, selectedQuery["typeid"])
            assertEquals("1", selectedQuery["page"])
            main { authority.admit() }

            release.complete(Unit)
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working }
            assertNull("Removing only the filter overlay must not cancel its admitted Home read", flow.modern.failure)
            val published = requireNotNull(flow.modern.home)
            assertNotSame("The delayed producer response must replace the original catalogue", initial, published)
            assertEquals(option.value, published.selectedFilters[filter.id])
            assertEquals("A secondary filter must preserve the original primary", initialPrimary, flow.modern.homePrimary)
            val items = published.sections.single().items
            assertEquals(listOf("87100", "87101"), items.map { it.summary.identity.remoteBookId })
            assertEquals(listOf("Delayed filter catalogue 0", "Delayed filter catalogue 1"), items.map { it.summary.title })
            assertTrue(items.all { it.summary.identity.sourceId == sourceId && it.thread?.boardId == "49" && it.thread?.typeId == option.value })
            assertFalse(published.complete)
            assertNotNull(published.nextCursor)
            composeRule.onNodeWithTag("source-home-book-87100").assertIsDisplayed()
            assertEquals("No retry or replacement read may rescue the disposed selection", 2, requests.size)
            assertEquals(published.selectedFilters, JSONObject(requireNotNull(preferences.getString(sourceId, null))).let { saved ->
                saved.keys().asSequence().associateWith { saved.getString(it) }
            })
            main {
                authority.admit() // Re-admit the ORIGINAL proof; do not substitute a newly captured authority.
                assertSame(session, flow.sourceMediaSession(installed))
                assertEquals(policy, library.sourceRemotePolicy(sourceId))
                assertEquals(installed.packageSha256, installer.activePackage?.packageSha256)
                assertEquals(installed.effectiveGrantFingerprint, installer.activePackage?.effectiveGrantFingerprint)
            }
        } finally {
            release.complete(Unit)
            composeRule.mainClock.autoAdvance = true
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { try { if (flowCreated) flow.close() } finally { coverCache.clear() } }
            preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
        }
    }

    @Test
    fun modernHomeExpandedFilterShowsEveryOptionWithoutReadsAndRestoresCataloguePosition() {
        val external = externalProvider(needHome = true)
        val homeWire = JSONObject(requireNotNull(external.home).toString(Charsets.UTF_8))
        val variables = homeWire.getJSONObject("board49").getJSONObject("Variables")
        val template = variables.getJSONArray("forum_threadlist").getJSONObject(0).toString()
        // A full, non-final page remains valid for both all-types and filtered producer reads.
        variables.put("tpp", "24")
        variables.getJSONObject("forum").put("threads", "48")
        variables.put("forum_threadlist", JSONArray().apply {
            repeat(24) { index ->
                put(JSONObject(template).apply {
                    put("tid", (86500 + index).toString())
                    put("subject", "Panel catalogue ${index.toString().padStart(2, '0')}")
                    put("author", "分栏作者${index}：" + "长".repeat(20 + index % 3 * 31) + "终")
                    put("views", (970 + index).toString())
                    // A unique view count is the final metadata segment, after unequal long author passages.
                    remove("dblastpost")
                })
            }
        })
        val input = external.copy(home = homeWire.toString().toByteArray(Charsets.UTF_8))
        val extraTypes = (1000..1023).associate { it.toString() to "Panel type $it" }
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val sourceId = "org.tsuyomi.yamibo"
        val original = preferences.getString(sourceId, null)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val fontScale = androidx.compose.runtime.mutableFloatStateOf(1f)
        val listMode = androidx.compose.runtime.mutableStateOf(false)
        val windowWidth = androidx.compose.runtime.mutableStateOf(360.dp)
        val environment = androidx.compose.runtime.mutableStateOf(DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        ))
        lateinit var flow: SourceFlowController
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        val coverCache = SourceCoverCache(context)
        var flowCreated = false
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        val rowTag = "source-home-v2-filter-type"
        fun row() = composeRule.onNodeWithTag(rowTag)
        fun arrow(expanded: Boolean) = composeRule.onNode(
            hasContentDescription(context.getString(if (expanded) R.string.modern_source_filters_expanded else R.string.modern_source_filters_collapsed)) and
                hasAnyAncestor(hasTestTag(rowTag)),
        )
        fun panelOption(label: String) = composeRule.onNode(hasText(label) and hasAnyAncestor(hasTestTag("filter-capsule-panel")))
        fun rowOption(label: String) = composeRule.onNode(hasText(label) and hasAnyAncestor(hasTestTag(rowTag)))
        fun assertFullyVisible(option: SemanticsNodeInteraction, viewport: SemanticsNodeInteraction) {
            option.assertIsDisplayed().assertIsEnabled()
            val full = option.getUnclippedBoundsInRoot()
            val boundary = viewport.getUnclippedBoundsInRoot()
            assertTrue("Option must fit wholly inside its viewport: $full / $boundary",
                full.left >= boundary.left && full.right <= boundary.right && full.top >= boundary.top && full.bottom <= boundary.bottom)
            val node = option.fetchSemanticsNode()
            with(node.layoutInfo.density) {
                assertEquals("Option width must not be ancestor-clipped", (full.right - full.left).toPx(), node.boundsInRoot.width, 1f)
                assertEquals("Option height must not be ancestor-clipped", (full.bottom - full.top).toPx(), node.boundsInRoot.height, 1f)
            }
        }
        try {
            main {
                preferences.edit().remove(sourceId).commit()
                installed = install(input)
                installer = SourceInstallController(context, library)
                assertNotNull(installer.activateInstalledSource(sourceId))
                flow = homeFlow(input, requests, extraTypes = extraTypes) {}
                flowCreated = true
                flow.open(installed)
                flow.modern.loadHome(selected = mapOf("board" to "49", "type" to "1023"))
                assertNull(flow.modern.failure)
            }
            val initial = requireNotNull(flow.modern.home)
            val options = initial.filters.single { it.id == "type" }.options
            assertEquals(26, options.size) // Neutral all + existing 119 + 24 supplied numeric types, below producer cap 128.
            assertEquals(24, initial.sections.single().items.size)
            val before = requests.size
            assertEquals("A saved selection must use one actual selected GET, with no default probe", 1, before)
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(windowWidth.value, 640.dp))) {
                    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(
                        androidx.compose.ui.platform.LocalDensity.current.density, fontScale.floatValue)) {
                    DisplayEnvironmentProvider(environment.value) { TsuyomiTheme(environment.value) {
                        val nav = rememberNavController()
                        val routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        NavHost(nav, startDestination = Routes.SourceHome,
                            enterTransition = { androidx.compose.animation.EnterTransition.None }, exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.SourceHome) { entry ->
                                ModernSourceHome(routes, nav, installed, entry, list = listMode.value)
                            }
                        }
                    } }
                    }
                }
            }
            val grid = composeRule.onNodeWithTag("source-home-v2")
            grid.performScrollToIndex(1)
            composeRule.waitForIdle()
            val rowPosition = row().getUnclippedBoundsInRoot()
            val bookPosition = composeRule.onNodeWithText("Panel catalogue 00").assertIsDisplayed().getUnclippedBoundsInRoot()
            fun assertOriginalCatalogue() {
                assertEquals(rowPosition, row().getUnclippedBoundsInRoot())
                assertEquals(bookPosition, composeRule.onNodeWithText("Panel catalogue 00").assertIsDisplayed().getUnclippedBoundsInRoot())
                rowOption("Panel type 1023").assertIsSelected()
                assertFullyVisible(rowOption("Panel type 1023"), composeRule.onNode(hasTestTag("filter-capsule-scroll") and hasAnyAncestor(hasTestTag(rowTag))))
            }
            assertOriginalCatalogue()
            arrow(false).assertIsDisplayed().performClick()
            val panel = composeRule.onNodeWithTag("filter-capsule-panel").assertIsDisplayed()
            assertEquals(options.size, composeRule.onAllNodes(hasAnyAncestor(hasTestTag("filter-capsule-panel")) and hasClickAction()).fetchSemanticsNodes().size)
            for (option in options) {
                val chip = panelOption(option.label).performScrollTo()
                assertFullyVisible(chip, panel)
                panelOption("Panel type 1023").assertIsSelected()
                assertEquals("Panel browsing must not move the catalogue", rowPosition, row().getUnclippedBoundsInRoot())
                assertEquals(before, requests.size)
            }
            arrow(true).performClick()
            panel.assertDoesNotExist()
            assertOriginalCatalogue()
            assertEquals(before, requests.size)
            assertSame(initial, flow.modern.home)

            arrow(false).performClick()
            panelOption("Panel type 1023").performScrollTo().assertIsSelected().performClick()
            panel.assertDoesNotExist()
            assertOriginalCatalogue()
            assertSame(initial, flow.modern.home)
            assertEquals(before, requests.size)

            arrow(false).performClick()
            panelOption("Controlled type 119").performScrollTo().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home?.selectedFilters?.get("type") == "119" }
            assertNull(flow.modern.failure)
            panel.assertDoesNotExist()
            rowOption("Controlled type 119").assertIsSelected().assertIsDisplayed()
            assertEquals(before + 1, requests.size)
            assertEquals("119", query(requests.last().url)["typeid"])
            assertEquals("1", query(requests.last().url)["page"])
            composeRule.onNodeWithTag("source-home-primary-tabs").assertIsDisplayed()

            arrow(false).performClick()
            panelOption("Panel type 1023").performScrollTo().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home?.selectedFilters?.get("type") == "1023" }
            assertNull(flow.modern.failure)
            assertEquals(before + 2, requests.size)
            assertEquals("1023", query(requests.last().url)["typeid"])
            panel.assertDoesNotExist()
            assertOriginalCatalogue() // The original query restores its nonzero catalogue anchor, not the new query's top.
            fun primaryOption(value: String) = composeRule.onNode(
                hasText(requireNotNull(flow.modern.homeNavigation).filters.first().options.single { it.value == value }.label) and
                    hasAnyAncestor(hasTestTag("source-home-primary-tabs")))
            primaryOption("55").performScrollTo().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == "55" }
            assertEquals("all", requireNotNull(flow.modern.home).selectedFilters["type"])
            assertEquals(before + 3, requests.size)
            composeRule.waitForIdle()
            val viewports = flow.modern.homeViewports
            val retainedBoardQuery = viewports.keys.last()
            val retainedBoardAnchor = viewports.getValue(retainedBoardQuery).grid
            primaryOption("49").performScrollTo().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == "49" && flow.modern.home != null }
            assertEquals("Cached primary return must perform no HTTP", before + 3, requests.size)
            assertEquals("1023", requireNotNull(flow.modern.home).selectedFilters["type"])
            assertOriginalCatalogue()
            val expiredQuery = viewports.keys.last()
            // Seed the paired storage slot explicitly to prove pair eviction, not native rendering.
            main { viewports.getValue(expiredQuery).native = "paired-anchor-fixture" }
            for (type in extraTypes.keys.take(13)) {
                main { flow.modern.selectHomeFilter(requireNotNull(flow.modern.home), "type", type) }
                composeRule.waitForIdle()
            }
            assertTrue("Secondary query viewports must remain bounded", viewports.size <= MODERN_SOURCE_HOME_CACHE_LIMIT)
            assertFalse("Grid and native anchors are evicted together", expiredQuery in viewports)
            assertTrue("A cached primary's actual anchor is protected from secondary-query eviction", retainedBoardQuery in viewports)
            assertEquals(retainedBoardAnchor, viewports.getValue(retainedBoardQuery).grid)
            val beforeCachedReturn = requests.size
            primaryOption("55").performScrollTo().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == "55" }
            primaryOption("49").performScrollTo().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == "49" }
            assertEquals(beforeCachedReturn, requests.size)
            composeRule.waitForIdle()
            val pairedQuery = viewports.keys.last()
            val standardAnchor = viewports.getValue(pairedQuery).grid

            composeRule.runOnIdle {
                fontScale.floatValue = 2f
                environment.value = environment.value.copy(
                    preferences = environment.value.preferences.copy(displayPreference = DisplayPreference.EINK),
                    effectiveProfile = DisplayProfile.EINK, decisionReason = DisplayDecisionReason.MANUAL_EINK,
                    motionPolicy = MotionPolicy.INSTANT)
            }
            fun contentAction(label: String) = composeRule.onNode(hasText(label) and hasAnyAncestor(hasTestTag("source-home-content-page-controls")))
            fun nativeStatus() = composeRule.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and hasAnyAncestor(hasTestTag("source-home-content-page-controls")))
                .fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text].map { text -> text.text } }
            fun nativeBooks() = composeRule.onAllNodes(hasText("Panel catalogue ", substring = true)).fetchSemanticsNodes()
                .flatMap { it.config[SemanticsProperties.Text].map { text -> text.text } }.filter { it.startsWith("Panel catalogue ") }.sorted()
            val nextLabel = context.getString(org.tsuyomi.core.ui.R.string.coreui_pagination_next)
            composeRule.onNodeWithTag("source-home-primary-tabs").assertIsDisplayed()
            composeRule.onNodeWithTag("source-home-v2-filter-type").assertDoesNotExist()
            composeRule.onNodeWithTag("source-home-toggle-filters").assertIsDisplayed()
            composeRule.onNodeWithTag("source-home-eink-filter-panel").assertDoesNotExist()
            contentAction(nextLabel).assertIsEnabled().performClick()
            val nativeBeforeBooks = nativeBooks()
            val nativeBeforeStatus = nativeStatus()
            val nativeBeforeBounds = grid.getUnclippedBoundsInRoot()
            assertEquals("Display profiles share one bounded query entry, not duplicate protected slots", pairedQuery,
                viewports.keys.last())
            assertEquals(standardAnchor, viewports.getValue(pairedQuery).grid)
            assertNotNull(viewports.getValue(pairedQuery).native)
            assertTrue(nativeBeforeBooks.isNotEmpty())
            composeRule.onNodeWithTag("source-home-toggle-filters").performClick()
            composeRule.onNodeWithTag("source-home-eink-filter-panel").assertIsDisplayed()
            composeRule.onNodeWithTag("source-home-primary-tabs").assertIsDisplayed()
            assertEquals(nativeBeforeStatus, nativeStatus())
            assertEquals(nativeBeforeBounds, grid.getUnclippedBoundsInRoot())
            composeRule.onNodeWithTag("source-home-toggle-filters").performClick()
            assertEquals(nativeBeforeBooks, nativeBooks())
            assertEquals(nativeBeforeStatus, nativeStatus())
            composeRule.onNodeWithTag("source-home-toggle-filters").performClick()
            contentAction(nextLabel).assertIsEnabled().performClick()
            composeRule.onNodeWithTag("source-home-eink-filter-panel").assertDoesNotExist()
            val restoredNativeBooks = nativeBooks()
            val restoredNativeStatus = nativeStatus()
            primaryOption("55").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == "55" }
            primaryOption("49").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == "49" }
            assertEquals(restoredNativeBooks, nativeBooks())
            assertEquals(restoredNativeStatus, nativeStatus())
            assertTrue(viewports.size <= MODERN_SOURCE_HOME_CACHE_LIMIT)
            assertEquals("Native local paging, filter disclosure and cached primary return must not read HTTP", beforeCachedReturn, requests.size)
            val admittedBeforeRegroup = requireNotNull(flow.modern.home)
            val section = admittedBeforeRegroup.sections.first { it.items.size >= 6 }
            val sixth = section.items[5].summary
            val sixthKey = "${section.id}:${sixth.identity.remoteBookId}"
            fun sixthFocused() = viewports[pairedQuery]?.native?.endsWith(sixthKey) == true
            fun assertSixthVisible() {
                assertTrue("The semantic topic must be rendered, not merely saved in a stale row key",
                    composeRule.onNodeWithTag("source-home-book-${sixth.identity.remoteBookId}").isDisplayed() ||
                        composeRule.onNodeWithTag("source-home-book-${sixth.identity.remoteBookId}-metadata").isDisplayed())
                assertTrue("A restoration echo must preserve the nonleading semantic topic", sixthFocused())
                assertSame(admittedBeforeRegroup, flow.modern.home)
                assertEquals(beforeCachedReturn, requests.size)
            }
            composeRule.runOnIdle { listMode.value = true }
            composeRule.waitForIdle()
            var nativeTurns = 0
            while (!sixthFocused() && nativeTurns < 64) {
                contentAction(nextLabel).assertIsEnabled().performClick()
                composeRule.waitForIdle()
                nativeTurns++
            }
            assertSixthVisible()
            // Sixth topic is not the leading key of the three-column row starting at topic four.
            composeRule.runOnIdle { listMode.value = false }
            composeRule.waitForIdle()
            assertSixthVisible()
            // The same topic moves to the four-column row starting at topic five, without server traversal.
            composeRule.runOnIdle { windowWidth.value = 760.dp }
            composeRule.waitForIdle()
            assertSixthVisible()
            composeRule.runOnIdle { windowWidth.value = 360.dp }
            composeRule.waitForIdle()
            assertSixthVisible()
            val terminalSiblings = section.items.subList(6, 9)
            assertEquals(3, terminalSiblings.map { requireNotNull(it.thread?.authorReference).name.length }.distinct().size)
            assertTrue(terminalSiblings.all { requireNotNull(it.thread?.authorReference).name.length > 20 })
            val seenTerminalTopics = mutableSetOf<String>()
            var unequalTerminalOverlap = false
            fun observeTerminalSegments() {
                var visibleCells = 0
                var terminalCells = 0
                terminalSiblings.forEach { item ->
                    val id = item.summary.identity.remoteBookId
                    val tag = "source-home-book-$id-metadata"
                    if (composeRule.onNodeWithTag(tag).isDisplayed()) visibleCells++
                    val marker = requireNotNull(item.thread?.viewCount).toString()
                    val cell = hasTestTag(tag)
                    val candidates = composeRule.onAllNodes(hasText(marker, substring = true) and (cell or hasAnyAncestor(cell)),
                        useUnmergedTree = true)
                    if (candidates.fetchSemanticsNodes().indices.any { candidates[it].isDisplayed() }) {
                        terminalCells++
                        seenTerminalTopics.add(id)
                    }
                }
                if (visibleCells == 3 && terminalCells in 1..2) unequalTerminalOverlap = true
            }
            observeTerminalSegments()
            var terminalTurns = 0
            while (seenTerminalTopics.size < terminalSiblings.size && terminalTurns < 128) {
                contentAction(nextLabel).assertIsEnabled().performClick()
                composeRule.waitForIdle()
                observeTerminalSegments()
                terminalTurns++
            }
            assertTrue("A short terminal cell must coexist with a sibling's continuing long passage", unequalTerminalOverlap)
            assertEquals("Every sibling's complete terminal view-count segment must be reachable",
                terminalSiblings.map { it.summary.identity.remoteBookId }.toSet(), seenTerminalTopics)
            contentAction(nextLabel).assertIsEnabled().performClick()
            composeRule.waitForIdle()
            assertSame(admittedBeforeRegroup, flow.modern.home)
            assertEquals("Complete unequal metadata traversal must remain native", beforeCachedReturn, requests.size)
            main { flow.modern.retire() }
            composeRule.waitForIdle()
            assertTrue(viewports.isEmpty())
            assertEquals(beforeCachedReturn, requests.size)
            assertTrue(runBlocking { library.readerHistoryEntries().isEmpty() })
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main {
                try { if (flowCreated) flow.close() } finally { coverCache.clear() }
            }
            preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
        }
    }

    @Test
    fun browseSourceEntryRetiresOldModernHomeOnlyWhenThePreparedTargetCommits() = runBlocking {
        exerciseBrowseModernHomeEntry(navigateAway = false)
    }

    @Test
    fun leavingBrowseDuringPreparationCannotRetireOrNavigateTheNewForeground() = runBlocking {
        exerciseBrowseModernHomeEntry(navigateAway = true)
    }

    @Test
    fun newerHomeSessionDuringBrowsePreparationIsNotClearedByItsCompletion() = runBlocking {
        exerciseBrowseModernHomeEntry(navigateAway = false, replaceSession = true)
    }

    private suspend fun exerciseBrowseModernHomeEntry(navigateAway: Boolean, replaceSession: Boolean = false) {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val first = install(input)
            val installer = SourceInstallController(context, library)
            installer.restoreInstalled()
            val target = installSignedSwitchOverlay(installer, "source-switch-home")
            assertNotNull(installer.activateInstalledSource(first.manifest.sourceId.value))
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val original = preferences.getString(first.manifest.sourceId.value, null)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var rejectNext = false
            val wire = FixtureTransport { request ->
                requests += request
                if (rejectNext) throw java.io.IOException("Controlled retained Home failure")
                HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "application/json; charset=utf-8"),
                    homeWire(input, request).toString().toByteArray(Charsets.UTF_8))
            }
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                if (pkg.manifest.sourceId == target.manifest.sourceId) {
                    entered.complete(Unit)
                    release.await()
                    FakeSession()
                } else {
                    val sdk = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                        nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
                    ExtensionSourceFlowSession(sdk, { throw AssertionError("Unexpected browser verification") },
                        SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
                }
            }
            val nav = NavHostController(context).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Browse) {
                    composable(Routes.Browse) {}; composable(Routes.SourceHome) {}; composable(Routes.Library) {}
                }
            }
            val coverCache = SourceCoverCache(context)
            val routes = SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {})
            try {
                flow.open(first)
                flow.modern.loadHome(selected = mapOf("board" to "49", "type" to "119"))
                assertNull(flow.modern.failure)
                val retained = requireNotNull(flow.modern.home)
                rejectNext = true
                flow.modern.loadHome(append = true, recoveryOwnerId = requireNotNull(nav.currentBackStackEntry).id)
                val retainedFailure = requireNotNull(flow.modern.failure)
                val requestsBeforeNavigation = requests.size
                routes.navigateToSourceHome()
                assertSame("Same-source entry must not erase admitted modern content", retained, flow.modern.home)
                assertEquals(retainedFailure, flow.modern.failure)
                assertTrue(nav.popBackStack())
                assertNotNull(installer.activateInstalledSource(target.manifest.sourceId.value))
                coroutineScope {
                    val opening = async { routes.navigateToSourceHome() }
                    try {
                        withTimeout(10_000) { entered.await() }
                        assertEquals(first.packageSha256, flow.operationPackage?.packageSha256)
                        assertSame(retained, flow.modern.home)
                        if (navigateAway) nav.navigate(Routes.Library)
                        var replacement: SourceHomePageV2? = null
                        if (replaceSession) {
                            rejectNext = false
                            assertTrue(flow.reopenWithStoredCredentials())
                            flow.modern.loadHome(selected = mapOf("board" to "60", "type" to "121"))
                            replacement = requireNotNull(flow.modern.home)
                        }
                        release.complete(Unit)
                        opening.await()
                        if (replaceSession) {
                            assertEquals(Routes.Browse, nav.currentDestination?.route)
                            assertEquals(first.packageSha256, flow.operationPackage?.packageSha256)
                            assertSame(replacement, flow.modern.home)
                            assertNull(flow.modern.failure)
                        } else if (navigateAway) {
                            assertEquals(Routes.Library, nav.currentDestination?.route)
                            assertEquals(first.packageSha256, flow.operationPackage?.packageSha256)
                            assertSame(retained, flow.modern.home)
                            assertEquals(retainedFailure, flow.modern.failure)
                        } else {
                            assertEquals(Routes.SourceHome, nav.currentDestination?.route)
                            assertEquals(target.packageSha256, flow.operationPackage?.packageSha256)
                            assertNull(flow.modern.home)
                            assertNull(flow.modern.homeNavigation)
                            assertNull(flow.modern.homePrimary)
                            assertNull(flow.modern.failure)
                            assertTrue(flow.modern.cachedHomeSelections().isEmpty())
                        }
                    } finally {
                        release.complete(Unit)
                        opening.cancel()
                    }
                }
                assertEquals("Navigation must not read the previous source; only the independently requested replacement may read",
                    if (replaceSession) 1 else 0, requests.size - requestsBeforeNavigation)
                if (!navigateAway && !replaceSession) {
                    val ownerId = requireNotNull(nav.currentBackStackEntry).id
                    rejectNext = false
                    assertEquals(SourceHomeSwitchResult.OPENED_HOME, routes.switchSourceHome(first.manifest.sourceId.value))
                    assertEquals(retained, flow.modern.home)
                    assertEquals(retainedFailure, flow.modern.failure)
                    assertTrue(flow.modern.homeAppendFailure)
                    flow.modern.appendHomeIfCurrent(requireNotNull(flow.modern.home), ownerId)
                    assertEquals("A failed append still needs explicit retry", requestsBeforeNavigation, requests.size)
                    flow.modern.loadHome(append = true, recoveryOwnerId = ownerId)
                    assertNull(flow.modern.failure)
                    assertEquals(requests[requestsBeforeNavigation - 1].url, requests.last().url)
                    val appended = requireNotNull(flow.modern.home)
                    assertEquals(retained.selectedFilters, appended.selectedFilters)
                    assertTrue(appended.sections.any { section -> section.items.any { it.summary.identity.remoteBookId == "86422" } })
                }
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally {
                release.complete(Unit)
                flow.close()
                coverCache.clear()
                preferences.edit().apply {
                    if (original == null) remove(first.manifest.sourceId.value) else putString(first.manifest.sourceId.value, original)
                }.commit()
            }
        }
    }

    @Test
    fun retiredNativeVerificationAbortAndDisposalCannotClearAReplacementHomeChallenge() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val installer = SourceInstallController(context, library)
            installer.restoreInstalled()
            assertNotNull(installer.activateInstalledSource(installed.manifest.sourceId.value))
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val challenges = mutableSetOf(1, 2)
            val flow = homeFlow(input, requests, verificationRequests = challenges) {}
            val models = ViewModelStore()
            val lifecycle = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
            val nav = NavHostController(context).apply {
                setLifecycleOwner(lifecycle)
                setViewModelStore(models)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.SourceHome) {
                    composable(Routes.SourceHome) {}; composable(Routes.Verification) {}
                }
            }
            val coverCache = SourceCoverCache(context)
            val routes = SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {})
            try {
                flow.open(installed)
                val origin = requireNotNull(nav.currentBackStackEntry)
                flow.modern.loadHome(selected = mapOf("board" to "49", "type" to "119"), recoveryOwnerId = origin.id)
                val original = requireNotNull(flow.modern.readVerification("home", origin.id))
                routes.navigateToNativeReadVerification(installed, original,
                    { flow.modern.readVerification("home", origin.id) === original }, flow.modern::clearReadVerification,
                    automaticRenewal = true)
                val verification = requireNotNull(nav.currentBackStackEntry)
                assertTrue(requireNotNull(routes.nativeReadVerification(verification.id)).automaticRenewal)
                assertTrue(flow.reopenWithStoredCredentials())
                flow.modern.loadHome(selected = mapOf("board" to "55", "type" to "120"), recoveryOwnerId = origin.id)
                val replacement = requireNotNull(flow.modern.readVerification("home", origin.id))
                assertNotSame(original, replacement)
                origin.savedStateHandle[NativeReadSessionOnlyKey] = "replacement-origin-state"
                val retirement = flow.mediaRetirement
                routes.abortAutomaticNativeReadRenewal(verification.id)
                routes.clearNativeReadVerification(verification.id)
                assertNull(routes.nativeReadVerification(verification.id))
                assertSame(replacement, flow.modern.readVerification("home", origin.id))
                assertFalse(flow.modern.verificationNavigationBlocked)
                assertEquals("replacement-origin-state", origin.savedStateHandle.get<String>(NativeReadSessionOnlyKey))
                assertEquals(retirement, flow.mediaRetirement)
                assertEquals(verification.id, nav.currentBackStackEntry?.id)
                assertEquals(2, requests.size)
                assertTrue(requests.all { it.method == NetworkMethod.GET })
            } finally { models.clear(); flow.close(); coverCache.clear() }
        }
    }

    @Test
    fun blockedColdHomeLoginReturnsToPendingPrimaryWithoutReplayingTheRetiredRequest() {
        exerciseBlockedHomeLogin(HomeLoginTarget.PRIMARY)
    }

    @Test
    fun blockedPopulatedHomeLoginReturnsToTheSameQueryWithoutReplayingItsCursor() {
        exerciseBlockedHomeLogin(HomeLoginTarget.APPEND)
    }

    @Test
    fun restoredHomeFilterChallengeVerifiesAndRetriesFailedSelectionInsteadOfDisplayedPage() {
        exerciseBlockedHomeLogin(HomeLoginTarget.RESTORED_FILTER)
    }

    private enum class HomeLoginTarget { PRIMARY, APPEND, RESTORED_FILTER }

    private fun exerciseBlockedHomeLogin(target: HomeLoginTarget) {
        val pendingPrimary = target == HomeLoginTarget.PRIMARY
        val switchFilter = target == HomeLoginTarget.RESTORED_FILTER
        var overlay: String? = null
        val input = externalProvider(needHome = true)
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val challenges = mutableSetOf<Int>()
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val sourceId = "org.tsuyomi.yamibo"
        val original = preferences.getString(sourceId, null)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val coverCache = SourceCoverCache(context)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        lateinit var flow: SourceFlowController
        lateinit var nav: NavHostController
        lateinit var routes: SourceRouteOwner
        lateinit var homeEntry: androidx.navigation.NavBackStackEntry
        val sessions = org.tsuyomi.core.security.VerifiedBrowserSessionStore(context)
        val partition = org.tsuyomi.core.security.SourceCredentialPartition(sourceId, HttpsOrigin("https://bbs.yamibo.com"))
        suspend fun saveOfflineBrowser(value: String, complete: suspend (suspend () -> Unit) -> Boolean): Boolean {
            val session = ControlledWebLoginSession(context, sourceId,
                installed.manifest.capabilities.webLogin.origins, SourceCredentialStore(context))
            try {
                val view = session.open(partition.origin.canonical)
                // Never attach: no page load can precede this deterministic network fence.
                view.settings.blockNetworkLoads = true
                view.settings.userAgentString = "fixture-home-return/1"
                assertTrue(suspendCancellableCoroutine { continuation ->
                    android.webkit.CookieManager.getInstance().setCookie(partition.origin.canonical,
                        "fixture_session=$value; Path=/; Secure") { continuation.resume(it) }
                })
                return complete {
                    val capture = session.captureCredentials()
                    val store = org.tsuyomi.core.security.VerifiedBrowserSessionStore(context)
                    require(capture.metadataFailure == null)
                    capture.sessions.forEach { (origin, saved) ->
                        if (saved != null) store.put(org.tsuyomi.core.security.SourceCredentialPartition(sourceId,
                            org.tsuyomi.shared.sourcecontract.HttpsOrigin(origin)), saved)
                    }
                    session.cancel()
                }
            } finally { session.cancel() }
        }
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        main {
            preferences.edit().remove(sourceId).commit()
            install(input)
            installer = SourceInstallController(context, library)
            installer.restoreInstalled()
            if (switchFilter) overlay = installSignedSwitchOverlay(installer, "source-switch-home").manifest.sourceId.value
            installed = requireNotNull(installer.activateInstalledSource(sourceId))
            assertTrue("The route fixture must expose the exact approved package in its trusted installed catalog",
                installer.trustedInstalledPackages.any { it.manifest.sourceId == installed.manifest.sourceId &&
                    it.packageSha256 == installed.packageSha256 && it.effectiveGrantFingerprint == installed.effectiveGrantFingerprint })
            flow = homeFlow(input, requests, verificationRequests = if (pendingPrimary) emptySet() else challenges,
                loginRequiredRequests = if (pendingPrimary) challenges else emptySet(), switchOverlay = overlay) {}
            flow.open(installed)
            flow.modern.loadHome(selected = mapOf("board" to "49", "type" to if (switchFilter) "119" else "all"))
            assertNull(flow.modern.failure)
        }
        try {
            composeRule.setContent {
                if (mounted.value) DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    nav = rememberNavController()
                    routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {},
                        automaticRenewalStarted = mutableMapOf(sourceId to android.os.SystemClock.elapsedRealtime())) }
                    NavHost(nav, startDestination = Routes.SourceHome,
                        enterTransition = { androidx.compose.animation.EnterTransition.None },
                        exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                        composable(Routes.SourceHome) { entry ->
                            androidx.compose.runtime.SideEffect { homeEntry = entry }
                            if (installer.activePackage?.manifest?.sourceId?.value == sourceId)
                                ModernSourceHome(routes, nav, installed, entry, list = false)
                        }
                        composable(Routes.Verification) {}
                    }
                } }
            }
            composeRule.waitForIdle()
            main { challenges += requests.size + 1 }
            if (pendingPrimary) {
                val label = requireNotNull(flow.modern.homeNavigation).filters.first().options.single { it.value == "55" }.label
                composeRule.onNode(hasText(label) and hasAnyAncestor(hasTestTag("source-home-primary-tabs")))
                    .performScrollTo().performClick()
            } else if (switchFilter) {
                main { flow.modern.selectHomeFilter(requireNotNull(flow.modern.home), "type", "all", homeEntry.id) }
            } else main { flow.modern.loadHome(append = true, recoveryOwnerId = homeEntry.id) }
            val expectedFailure = if (pendingPrimary) SourceFailureCodeV1.LOGIN_REQUIRED.wireValue else "verification-required"
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.failure == expectedFailure }
            if (pendingPrimary) {
                assertEquals(SourceFailureCodeV1.LOGIN_REQUIRED.wireValue, flow.modern.failure)
                assertNull("A guest login failure must not capture an exact-read capability", flow.modern.readVerification("home", homeEntry.id))
                assertFalse("Guest login must reach generic verification without retiring a native challenge", flow.modern.verificationNavigationBlocked)
                assertNull(flow.modern.cookieMetadataRequiredPackage)
            } else if (switchFilter) {
                val displayed = requireNotNull(flow.modern.home)
                val paused = requests.size
                assertEquals("119", displayed.selectedFilters["type"])
                assertNotNull(flow.modern.readVerification("home", homeEntry.id))
                main { assertEquals(SourceHomeSwitchResult.OPENED_HOME, routes.switchSourceHome(requireNotNull(overlay))) }
                composeRule.waitForIdle()
                main { assertEquals(SourceHomeSwitchResult.OPENED_HOME, routes.switchSourceHome(sourceId)) }
                composeRule.waitForIdle()
                assertEquals(displayed, flow.modern.home)
                assertEquals("verification-required", flow.modern.failure)
                assertEquals("all", flow.modern.homeFailedFilterSelections?.get("type"))
                assertNull("A retained page cannot revive a paused challenge", flow.modern.readVerification("home", homeEntry.id))
                assertTrue(flow.modern.verificationNavigationBlocked)
                assertEquals(paused, requests.size)
            } else {
                main { flow.modern.clearReadVerification() }
                composeRule.waitForIdle()
                assertTrue(flow.modern.verificationNavigationBlocked)
            }
            assertEquals(if (pendingPrimary) "55" else "49", flow.modern.homePrimary)
            assertEquals(!pendingPrimary, flow.modern.home != null)
            // Both StateView (cold tab) and the retained catalogue's inline failure must expose login.
            if (target == HomeLoginTarget.APPEND) composeRule.onNodeWithTag("source-home-v2")
                .performScrollToNode(hasText(context.getString(R.string.title_verification)))
            composeRule.onNodeWithText(context.getString(R.string.title_verification)).assertIsDisplayed().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { nav.currentDestination?.route == Routes.Verification }
            val beforeCompletion = requests.size
            lateinit var completedEntry: androidx.navigation.NavBackStackEntry
            main {
                completedEntry = requireNotNull(nav.currentBackStackEntry)
                assertSame(homeEntry, nav.previousBackStackEntry)
                assertEquals(if (pendingPrimary) null else installed.packageSha256,
                    homeEntry.savedStateHandle.get<String>(NativeReadSessionOnlyKey))
                assertNull("Login must not bind an exact native request", routes.nativeReadVerification(completedEntry.id))
                assertNull(completedEntry.savedStateHandle.get<Boolean>(NativeReadVerificationKey))
                assertNull("Ordinary login must not require cookie-metadata completion",
                    completedEntry.savedStateHandle.get<Boolean>(CookieMetadataVerificationKey))
                assertEquals(sourceId, completedEntry.savedStateHandle.get<String>(VerificationSourceIdKey))
                assertEquals(installed.packageSha256, completedEntry.savedStateHandle.get<String>(VerificationPackageShaKey))
                val routeCurrent = routes.controlledBrowserRouteOwner(completedEntry.id, installed)
                val sourceCurrent = flow.controlledBrowserOwner(installed)
                assertTrue("The displayed verification route must retain its browser binding", routeCurrent())
                assertTrue("Admission must own the original credential-sensitive source", sourceCurrent())
                val previousRevision = sessions.getSnapshot(partition)?.storageRevision
                val complete = routes.interactiveVerificationCompletion(completedEntry, installed, routeCurrent)
                if (switchFilter) {
                    val pending = runCatching {
                        complete {
                            flow.sourceBecameUnavailable()
                            throw CredentialUidPending()
                        }
                    }.exceptionOrNull()
                    assertTrue(pending is CredentialUidPending)
                    assertSame(completedEntry, nav.currentBackStackEntry)
                    assertNull(flow.operationPackage)
                    assertEquals(beforeCompletion, requests.size)
                }
                assertTrue(saveOfflineBrowser("home-return", complete))
                assertTrue(requireNotNull(sessions.getSnapshot(partition)).session.requestCookies.contains("fixture_session=home-return"))
                assertNotEquals(previousRevision, requireNotNull(sessions.getSnapshot(partition)).storageRevision)
                assertFalse("The real credential commit intentionally invalidates old admission", sourceCurrent())
                assertEquals("Admitted completion returns to its captured Home origin", Routes.SourceHome, nav.currentDestination?.route)
                assertNull("Admitted completion releases only its captured explicit-read flag",
                    homeEntry.savedStateHandle.get<String>(NativeReadSessionOnlyKey))
            }
            composeRule.waitUntil(conditionDescription = "Returned Home must load its retained query, not stay idle after off-route credential renewal",
                timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home != null }
            main {
                assertNull(homeEntry.savedStateHandle.get<String>(NativeReadSessionOnlyKey))
                assertNull(flow.modern.failure)
                assertEquals(mapOf("board" to if (pendingPrimary) "55" else "49", "type" to "all"), flow.modern.home?.selectedFilters)
                assertEquals("Exactly one first-page GET may follow explicit completed login", beforeCompletion + 1, requests.size)
                if (switchFilter) {
                    assertEquals("119", query(requests.first().url)["typeid"])
                    assertNull("Verification must not reload the visible filtered page", query(requests.last().url)["typeid"])
                    assertEquals(requests[beforeCompletion - 1].url, requests.last().url)
                }
                assertEquals("1", query(requests.last().url)["page"])
                assertEquals(if (pendingPrimary) "55" else "49", query(requests.last().url)["fid"])
                val committed = flow.modern.home
                val retirement = flow.mediaRetirement
                homeEntry.savedStateHandle[NativeReadSessionOnlyKey] = installed.packageSha256
                assertFalse(routes.completeVerification(completedEntry.id, current = { true },
                    saveSession = { fail("A completed route must reject before saving") }))
                assertSame(committed, flow.modern.home)
                assertEquals(retirement, flow.mediaRetirement)
                assertEquals(installed.packageSha256, homeEntry.savedStateHandle.get<String>(NativeReadSessionOnlyKey))
                assertEquals(Routes.SourceHome, nav.currentDestination?.route)
                // A recreated native route without its memory-only binding grants no completion.
                routes.navigateToVerification()
                val orphan = requireNotNull(nav.currentBackStackEntry)
                orphan.savedStateHandle[NativeReadVerificationKey] = true
                assertFalse(routes.completeVerification(orphan.id, current = { true },
                    saveSession = { fail("An orphan binding must reject before saving") }))
                assertSame(committed, flow.modern.home)
                assertEquals(retirement, flow.mediaRetirement)
                assertEquals(orphan.id, nav.currentBackStackEntry?.id)
                assertEquals(installed.packageSha256, homeEntry.savedStateHandle.get<String>(NativeReadSessionOnlyKey))
                orphan.savedStateHandle.remove<Boolean>(NativeReadVerificationKey)
                val oldRoute = routes.controlledBrowserRouteOwner(orphan.id, installed)
                val oldSource = flow.controlledBrowserOwner(installed)
                assertTrue(flow.reopenWithStoredCredentials())
                flow.modern.loadHome(selected = mapOf("board" to "60", "type" to "121"))
                val replacement = requireNotNull(flow.modern.home)
                val replacementRetirement = flow.mediaRetirement
                assertFalse(oldSource())
                assertFalse(routes.completeVerification(orphan.id, current = { oldRoute() && oldSource() },
                    saveSession = { fail("A replaced source must reject before saving") }))
                assertSame(replacement, flow.modern.home)
                assertEquals(replacementRetirement, flow.mediaRetirement)
                assertEquals(orphan.id, nav.currentBackStackEntry?.id)
                assertEquals(installed.packageSha256, homeEntry.savedStateHandle.get<String>(NativeReadSessionOnlyKey))
                assertTrue(library.readerHistoryEntries().isEmpty())
                val admittedSource = flow.controlledBrowserOwner(installed)
                var replacementGeneration = -1L
                var saveRetirement = -1L
                assertFalse(saveOfflineBrowser("saved-before-replacement") { save ->
                    routes.completeVerification(orphan.id, current = { oldRoute() && admittedSource() }, saveSession = {
                        save()
                        assertFalse("Saving credentials must not be confused with replacing the source", admittedSource())
                        assertTrue(flow.reopenWithStoredCredentials())
                        replacementGeneration = flow.mediaOwnerGeneration
                        saveRetirement = flow.mediaRetirement
                    })
                })
                assertTrue(requireNotNull(sessions.getSnapshot(partition)).session.requestCookies
                    .contains("fixture_session=saved-before-replacement"))
                assertEquals("Post-save rejection must not replace the newer source", replacementGeneration, flow.mediaOwnerGeneration)
                assertEquals("Post-save rejection must not retire newer work", saveRetirement, flow.mediaRetirement)
                assertEquals(orphan.id, nav.currentBackStackEntry?.id)
            }
            assertEquals(beforeCompletion + 2, requests.size)
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { flow.close(); coverCache.clear() }
            preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
        }
    }

    @Test
    fun modernHomeEmptyGridKeepsStateAndFilterRecoveryVisible() {
        val input = externalProvider(needHome = true)
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val sourceId = "org.tsuyomi.yamibo"
        val original = preferences.getString(sourceId, null)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        lateinit var flow: SourceFlowController
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        val coverCache = SourceCoverCache(context)
        var flowCreated = false
        var rejectNext = false
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        val rowTag = "source-home-primary-tabs"
        fun rowOption(value: String) = composeRule.onNode(
            hasText(requireNotNull(flow.modern.homeNavigation).filters.first().options.single { it.value == value }.label) and
                hasAnyAncestor(hasTestTag(rowTag)))
        fun selectBoard(value: String) { rowOption(value).performScrollTo().assertIsDisplayed().assertIsEnabled().performClick() }
        try {
            main {
                preferences.edit().remove(sourceId).commit()
                installed = install(input)
                installer = SourceInstallController(context, library)
                assertNotNull(installer.activateInstalledSource(sourceId))
                flow = homeFlow(input, requests, emptyBoards = setOf("55")) { if (rejectNext) throw java.io.IOException("Controlled cold-tab failure") }
                flowCreated = true
                flow.open(installed)
                flow.modern.loadHome(selected = mapOf("board" to "49", "type" to "all"))
                assertNull(flow.modern.failure)
            }
            val initial = requireNotNull(flow.modern.home)
            val firstTitle = initial.sections.first { it.items.isNotEmpty() }.items.first().summary.title
            composeRule.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        val nav = rememberNavController()
                        val routes = remember(nav) { SourceRouteOwner(installer, flow, coverCache, nav, {}, library, {}) }
                        NavHost(nav, startDestination = Routes.SourceHome,
                            enterTransition = { androidx.compose.animation.EnterTransition.None }, exitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable(Routes.SourceHome) { entry -> ModernSourceHome(routes, nav, installed, entry, list = false) }
                        }
                    } }
                }
            }
            composeRule.onNodeWithText(firstTitle).assertIsDisplayed()
            val before = requests.size
            selectBoard("55")
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home?.selectedFilters?.get("board") == "55" }
            assertNull(flow.modern.failure)
            val empty = requireNotNull(flow.modern.home)
            assertTrue(empty.sections.isNotEmpty() && empty.sections.all { it.items.isEmpty() })
            assertTrue(empty.complete)
            assertNull(empty.nextCursor)
            assertEquals(mapOf("board" to "55", "type" to "all"), empty.selectedFilters)
            assertEquals(before + 1, requests.size)
            assertEquals("55", query(requests.last().url)["fid"])
            assertNull(query(requests.last().url)["typeid"])
            composeRule.onNodeWithTag("filter-capsule-panel").assertDoesNotExist()
            composeRule.onNodeWithText(firstTitle).assertDoesNotExist()
            val grid = composeRule.onNodeWithTag("source-home-v2").assertIsDisplayed()
            val emptyTitle = context.getString(R.string.modern_source_empty)
            grid.performScrollToNode(hasText(emptyTitle))
            composeRule.onNodeWithText(emptyTitle, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNodeWithText(context.getString(R.string.modern_source_next)).assertDoesNotExist()
            grid.performScrollToIndex(0)
            val expandMenus = SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)
            if (composeRule.onAllNodes(expandMenus).fetchSemanticsNodes().isNotEmpty()) {
                composeRule.onNode(expandMenus).performSemanticsAction(SemanticsActions.Expand)
            }
            rowOption("55")
                .assertIsSelected().assertIsDisplayed().assertIsEnabled()
            composeRule.onNodeWithTag("source-home-v2-filter-type").assertIsDisplayed()

            composeRule.onNodeWithTag("source-home-pager").performTouchInput { swipeRight() }
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home?.selectedFilters?.get("board") == "49" }
            assertNull(flow.modern.failure)
            assertEquals("Swipe back to cached primary performs no HTTP", before + 1, requests.size)
            rowOption("49")
                .assertIsSelected().assertIsDisplayed()
            composeRule.onNodeWithText(firstTitle).assertIsDisplayed()
            composeRule.onNodeWithText(emptyTitle).assertDoesNotExist()
            val admittedQuery = preferences.getString(sourceId, null)
            main { rejectNext = true }
            selectBoard("60")
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.failure != null }
            assertEquals("60", flow.modern.homePrimary)
            assertNull("A failed cold primary must not mount the previous board", flow.modern.home)
            assertEquals("A failed cold tab cannot replace the admitted saved query", admittedQuery, preferences.getString(sourceId, null))
            rowOption("60").assertIsSelected().assertIsDisplayed()
            composeRule.onNodeWithText(firstTitle).assertDoesNotExist()
            val failedCount = requests.size
            selectBoard("49")
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == "49" && flow.modern.home != null }
            assertEquals(failedCount, requests.size)
            composeRule.onNodeWithText(firstTitle).assertIsDisplayed()
            selectBoard("60")
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.homePrimary == "60" }
            assertEquals("Returning to a failed tab must not implicitly retry", failedCount, requests.size)
            assertNull(flow.modern.home)
            assertNotNull(flow.modern.failure)
            assertEquals("Revisiting a failed cold tab keeps its choices memory-only", admittedQuery, preferences.getString(sourceId, null))
            main { rejectNext = false }
            composeRule.onNodeWithText(context.getString(R.string.modern_source_refresh)).assertIsDisplayed().performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { !flow.modern.working && flow.modern.home?.selectedFilters?.get("board") == "60" }
            assertNull(flow.modern.failure)
            assertEquals(failedCount + 1, requests.size)
            assertEquals("60", query(requests.last().url)["fid"])
            assertEquals("1", query(requests.last().url)["page"])
            assertTrue(runBlocking { library.readerHistoryEntries().isEmpty() })
        } finally {
            try {
                try {
                    composeRule.runOnIdle { mounted.value = false }
                    composeRule.waitForIdle()
                } finally {
                    main {
                        try { if (flowCreated) flow.close() } finally { coverCache.clear() }
                    }
                }
            } finally {
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }


    @Test
    fun coldSavedFilteredHomeLoadsTheSelectedPageWithoutDefaultTraversal() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val sourceId = installed.manifest.sourceId.value
            val original = preferences.getString(sourceId, null)
            val selected = mapOf("board" to "60", "type" to "121")
            preferences.edit().putString(sourceId, JSONObject(selected).toString()).commit()
            val flow = homeFlow(input, requests) {}
            try {
                flow.open(installed)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
                assertEquals(selected, requireNotNull(flow.modern.home).selectedFilters)
                assertEquals("Controlled board 60", flow.modern.home?.title)
                assertEquals(listOf("60" to "121"), requests.map { query(it.url).let { query -> query["fid"] to query["typeid"] } })
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally {
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }

    @Test
    fun coldSavedFilteredHomeVerificationRetriesOnlyTheCapturedTarget() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val sourceId = installed.manifest.sourceId.value
            val original = preferences.getString(sourceId, null)
            val saved = "{\"board\":\"60\",\"type\":\"121\"}"
            preferences.edit().putString(sourceId, saved).commit()
            val flow = homeFlow(input, requests, verificationRequests = setOf(1)) {}
            try {
                flow.open(installed)
                val owner = "selected-home-renewal"
                flow.modern.loadHome(recoveryOwnerId = owner)
                assertEquals("verification-required", flow.modern.failure)
                assertNull(flow.modern.home)
                assertEquals(saved, preferences.getString(sourceId, null))
                assertEquals(listOf("60" to "121"), requests.map { query(it.url).let { query -> query["fid"] to query["typeid"] } })
                resumeHomeRenewal(flow, installed, input, requests, owner)
                assertNull(flow.modern.failure)
                assertEquals(mapOf("board" to "60", "type" to "121"), flow.modern.home?.selectedFilters)
                assertEquals(listOf("60" to "121", "60" to "121"), requests.map { query(it.url).let { query -> query["fid"] to query["typeid"] } })
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally {
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }

    @Test
    fun modernHomeDependentBoardTransitionUsesDeclaredDefaultFreshTypesAndNewCursor() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val sourceId = installed.manifest.sourceId.value
            val original = preferences.getString(sourceId, null)
            preferences.edit().remove(sourceId).commit()
            var rejectNext = false
            val verificationRequests = mutableSetOf<Int>()
            val flow = homeFlow(input, requests, verificationRequests = verificationRequests) { if (rejectNext) throw java.io.IOException("Controlled replacement failure") }
            try {
                flow.open(installed)
                flow.modern.loadHome()
                flow.modern.selectHomeFilter(requireNotNull(flow.modern.home), "type", "119")
                assertNull(flow.modern.failure)
                assertEquals("119", query(requests.last().url)["typeid"])
                val retained = linkedMapOf<String, SourceHomePageV2>("49" to requireNotNull(flow.modern.home))
                for ((board, type) in listOf("55" to "120", "60" to "121")) {
                    val old = requireNotNull(flow.modern.home)
                    val before = requests.size
                    flow.modern.selectHomeFilter(old, "board", board)
                    assertNull(flow.modern.failure)
                    assertEquals(before + 1, requests.size)
                    assertEquals(board, query(requests.last().url)["fid"])
                    assertNull(query(requests.last().url)["typeid"])
                    assertEquals("1", query(requests.last().url)["page"])
                    val page = requireNotNull(flow.modern.home)
                    assertEquals(mapOf("board" to board, "type" to "all"), page.selectedFilters)
                    assertEquals(listOf("all", type), page.filters.single { it.id == "type" }.options.map { it.value })
                    assertNotEquals(old.nextCursor, page.nextCursor)
                    flow.modern.loadHome(append = true)
                    assertNull(flow.modern.failure)
                    assertEquals(board, query(requests.last().url)["fid"])
                    assertEquals("2", query(requests.last().url)["page"])
                    assertNull(query(requests.last().url)["typeid"])
                    assertEquals(3, requireNotNull(flow.modern.home).sections.sumOf { it.items.size })
                    assertTrue(requireNotNull(flow.modern.home).complete)
                    flow.modern.selectHomeFilter(requireNotNull(flow.modern.home), "type", type)
                    assertNull(flow.modern.failure)
                    assertEquals(type, query(requests.last().url)["typeid"])
                    retained[board] = requireNotNull(flow.modern.home)
                }
                val cachedCount = requests.size
                flow.modern.selectHomePrimary("49")
                assertEquals(cachedCount, requests.size)
                assertSame(retained.getValue("49"), flow.modern.home)
                flow.modern.selectHomePrimary("60", expectedNavigation = retained.getValue("55"))
                assertEquals("A retired tab callback must not select against another mounted navigation", cachedCount, requests.size)
                assertEquals("49", flow.modern.homePrimary)
                assertSame(retained.getValue("49"), flow.modern.home)
                assertEquals("119", requireNotNull(flow.modern.home).selectedFilters["type"])
                flow.modern.loadHome(append = true)
                assertNull(flow.modern.failure)
                assertEquals("49", query(requests.last().url)["fid"])
                assertEquals("119", query(requests.last().url)["typeid"])
                assertEquals("2", query(requests.last().url)["page"])
                val merged49 = requireNotNull(flow.modern.home)
                assertEquals(4, merged49.sections.sumOf { it.items.size })
                assertFalse("A full filtered page does not prove filtered exhaustion", merged49.complete)
                assertNotNull(merged49.nextCursor)
                flow.modern.selectHomePrimary("55")
                assertSame(retained.getValue("55"), flow.modern.home)
                assertEquals(cachedCount + 1, requests.size)
                flow.modern.loadHome(append = true)
                assertNull(flow.modern.failure)
                assertEquals("55", query(requests.last().url)["fid"])
                assertEquals("120", query(requests.last().url)["typeid"])
                assertEquals("2", query(requests.last().url)["page"])
                assertEquals(4, requireNotNull(flow.modern.home).sections.sumOf { it.items.size })
                assertFalse(requireNotNull(flow.modern.home).complete)
                assertNotNull(requireNotNull(flow.modern.home).nextCursor)
                flow.modern.selectHomePrimary("60")
                val mounted = requireNotNull(flow.modern.home)
                assertSame(retained.getValue("60"), mounted)
                val saved = preferences.getString(sourceId, null)
                rejectNext = true
                flow.modern.selectHomeFilter(mounted, "type", "all")
                assertNotNull(flow.modern.failure)
                val replacementFailure = flow.modern.failure
                assertSame(mounted, flow.modern.home)
                assertEquals(saved, preferences.getString(sourceId, null))
                val failedCount = requests.size
                flow.modern.selectHomePrimary("49")
                assertSame(merged49, flow.modern.home)
                assertNull(flow.modern.failure)
                flow.modern.selectHomePrimary("60")
                assertSame(mounted, flow.modern.home)
                assertEquals(replacementFailure, flow.modern.failure)
                assertEquals(failedCount, requests.size)
                rejectNext = false
                flow.modern.selectHomeFilter(mounted, "type", "all")
                assertNull(flow.modern.failure)
                assertEquals("60", query(requests.last().url)["fid"])
                assertNull(query(requests.last().url)["typeid"])
                assertEquals("1", query(requests.last().url)["page"])
                val beforeRenewal = requests.size
                verificationRequests += beforeRenewal + 1
                verificationRequests += beforeRenewal + 2
                val recoveryOwner = "home-selected-first-page-renewal"
                flow.modern.selectHomeFilter(requireNotNull(flow.modern.home), "type", "121", recoveryOwner)
                assertEquals("verification-required", flow.modern.failure)
                resumeHomeRenewal(flow, installed, input, requests, recoveryOwner)
                assertEquals("verification-required", flow.modern.failure)
                resumeHomeRenewal(flow, installed, input, requests, recoveryOwner)
                assertNull(flow.modern.failure)
                assertEquals(3, requests.size - beforeRenewal)
                assertTrue("A selected first-page renewal must not issue unrelated default/probe GETs", requests.drop(beforeRenewal).all {
                    query(it.url).let { values -> values["fid"] == "60" && values["page"] == "1" && values["typeid"] == "121" }
                })
                assertEquals(mapOf("board" to "60", "type" to "121"), flow.modern.home?.selectedFilters)
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally {
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }



    @Test
    fun modernHomeSavedDependentTypeLoadsOneSelectedRequestWithoutDefaultBootstrap() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val sourceId = installed.manifest.sourceId.value
            val original = preferences.getString(sourceId, null)
            val saved = "{\"board\":\"60\",\"type\":\"121\"}"
            preferences.edit().putString(sourceId, saved).commit()
            val flow = homeFlow(input, requests) {}
            try {
                flow.open(installed)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
                val page = requireNotNull(flow.modern.home)
                assertEquals(mapOf("board" to "60", "type" to "121"), page.selectedFilters)
                assertEquals(listOf("all", "121"), page.filters.single { it.id == "type" }.options.map { it.value })
                assertEquals("Cold saved Home must request only its selected board/type", 1, requests.size)
                val query = query(requests.single().url)
                assertEquals("60", query["fid"])
                assertEquals("121", query["typeid"])
                assertEquals("1", query["page"])
                assertEquals(page.selectedFilters, JSONObject(requireNotNull(preferences.getString(sourceId, null))).let { persisted ->
                    persisted.keys().asSequence().associateWith { persisted.getString(it) }
                })
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally {
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }

    @Test
    fun modernHomeInvalidSavedChoiceKeepsItsPreferenceAfterProducerRejection() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val sourceId = installed.manifest.sourceId.value
            val original = preferences.getString(sourceId, null)
            val invalid = "{\"board\":\"49\",\"type\":\"999\"}"
            preferences.edit().putString(sourceId, invalid).commit()
            lateinit var flow: SourceFlowController
            flow = homeFlow(input, requests) {
                assertNull(flow.modern.home)
                assertEquals(invalid, preferences.getString(sourceId, null))
            }
            try {
                flow.open(installed)
                flow.modern.loadHome()
                assertEquals("invalid-input", flow.modern.failure)
                assertNull(flow.modern.home)
                assertEquals(1, requests.size)
                assertEquals("49", query(requests.single().url)["fid"])
                assertEquals("999", query(requests.single().url)["typeid"])
                assertEquals(invalid, preferences.getString(sourceId, null))
                assertTrue(library.readerHistoryEntries().isEmpty())
                val malformed = "{\"board\":60}"
                preferences.edit().putString(sourceId, malformed).commit()
                flow.modern.loadHome()
                assertEquals("invalid-input", flow.modern.failure)
                assertNull(flow.modern.home)
                assertEquals(1, requests.size) // No default fallback GET for a malformed saved preference.
                assertEquals(malformed, preferences.getString(sourceId, null))
            } finally {
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }

    @Test
    fun coldSavedLoginGatedHomeFallsBackOnceToPublicDefaultWithoutTrappingGuest() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val sourceId = installed.manifest.sourceId.value
            val original = preferences.getString(sourceId, null)
            val saved = "{\"board\":\"60\",\"type\":\"121\"}"
            preferences.edit().putString(sourceId, saved).commit()
            val flow = homeFlow(input, requests, loginRequiredRequests = setOf(1, 3)) {}
            try {
                flow.open(installed)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
                val page = requireNotNull(flow.modern.home)
                assertEquals(emptyMap<String, String>(), page.selectedFilters)
                assertEquals(listOf("60", "49"), requests.map { query(it.url)["fid"] })
                assertEquals(page.selectedFilters, JSONObject(requireNotNull(preferences.getString(sourceId, null))).let { persisted ->
                    persisted.keys().asSequence().associateWith { persisted.getString(it) }
                })
                // An explicit request for a login-gated board still reports login-required without silently falling back.
                flow.modern.loadHome(selected = mapOf("board" to "60", "type" to "all"))
                assertEquals("login-required", flow.modern.failure)
                assertEquals(listOf("60", "49", "60"), requests.map { query(it.url)["fid"] })
            } finally {
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }

    @Test
    fun modernHomeAccountAndReplacementCancellationPreserveAdmittedContinuation() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val sourceId = installed.manifest.sourceId.value
            val original = preferences.getString(sourceId, null)
            val selected = mapOf("board" to "60", "type" to "all")
            preferences.edit().putString(sourceId, JSONObject(selected).toString()).commit()
            var blockNext = false
            var entered = CompletableDeferred<Unit>()
            var release = CompletableDeferred<Unit>()
            val flow = homeFlow(input, requests) {
                if (blockNext) { entered.complete(Unit); withContext(kotlinx.coroutines.NonCancellable) { release.await() } }
            }
            try {
                flow.open(installed)
                for (account in listOf(true, false)) {
                    flow.modern.loadHome(selected = selected)
                    assertNull(flow.modern.failure)
                    val mounted = requireNotNull(flow.modern.home)
                    val saved = preferences.getString(sourceId, null)
                    entered = CompletableDeferred()
                    release = CompletableDeferred()
                    blockNext = true
                    val pending = async {
                        if (account) flow.modern.checkAccount()
                        else flow.modern.selectHomeFilter(mounted, "board", "49")
                    }
                    withTimeout(10_000) { entered.await() }
                    pending.cancel()
                    blockNext = false
                    if (!account) {
                        assertEquals("49", flow.modern.homePrimary)
                        assertNull("Pending board must never expose board 60 as board 49", flow.modern.home)
                        val count = requests.size
                        flow.modern.selectHomePrimary("60")
                        assertEquals("Returning while a retired response is suspended must use admitted cache", count, requests.size)
                    }
                    assertSame(mounted, flow.modern.home)
                    release.complete(Unit)
                    pending.join()
                    assertSame("Late response must not overwrite the returned cached board", mounted, flow.modern.home)
                    assertEquals(selected, mounted.selectedFilters)
                    assertEquals(saved, preferences.getString(sourceId, null))
                    val before = requests.size
                    flow.modern.loadHome(append = true)
                    assertNull(flow.modern.failure)
                    assertEquals(before + 1, requests.size)
                    assertEquals("60", query(requests.last().url)["fid"])
                    assertEquals("2", query(requests.last().url)["page"])
                    assertNull(query(requests.last().url)["typeid"])
                    assertEquals(selected, flow.modern.home?.selectedFilters)
                    assertEquals(3, requireNotNull(flow.modern.home).sections.sumOf { it.items.size })
                    assertEquals(saved, preferences.getString(sourceId, null))
                    if (!account) {
                        val merged = requireNotNull(flow.modern.home)
                        val cachedCount = requests.size
                        flow.modern.selectHomePrimary("49")
                        assertEquals("Returning to a canceled cold tab must not implicitly retry", cachedCount, requests.size)
                        assertNull(flow.modern.home)
                        assertEquals("cancelled", flow.modern.failure)
                        assertEquals("A canceled cold tab cannot replace the admitted saved query", saved, preferences.getString(sourceId, null))
                        flow.modern.selectHomePrimary("60")
                        assertSame(merged, flow.modern.home)
                        assertEquals(cachedCount, requests.size)
                    }
                }
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally {
                release.complete(Unit)
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }

    @Test
    fun modernHomeAbsentOrCancelledAppendRejectsWithoutChangingQueryAndRefreshRestoresMountedChoices() =
        cancelledHomeAppend(automatic = false)

    @Test
    fun modernHomeDirectCancellationOfAutomaticAppendRetiresCursor() = cancelledHomeAppend(automatic = true)

    private fun cancelledHomeAppend(automatic: Boolean) = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val sourceId = installed.manifest.sourceId.value
            val original = preferences.getString(sourceId, null)
            val selected = mapOf("board" to "60", "type" to "all")
            preferences.edit().putString(sourceId, JSONObject(selected).toString()).commit()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var blockNext = false
            val verificationRequests = mutableSetOf<Int>()
            lateinit var flow: SourceFlowController
            var expectedMounted: org.tsuyomi.source.extensionmanager.SourceHomePageV2? = null
            flow = homeFlow(input, requests, verificationRequests = verificationRequests) {
                if (expectedMounted != null) assertSame(expectedMounted, flow.modern.home)
                if (blockNext) { entered.complete(Unit); release.await() }
            }
            try {
                flow.open(installed)
                val initialSaved = preferences.getString(sourceId, null)
                flow.modern.loadHome(append = true)
                assertEquals("cursor-expired", flow.modern.failure)
                assertNull(flow.modern.home)
                assertTrue(requests.isEmpty())
                assertEquals(initialSaved, preferences.getString(sourceId, null))
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
                val mounted = requireNotNull(flow.modern.home)
                expectedMounted = mounted
                val saved = preferences.getString(sourceId, null)
                blockNext = true
                val pending = async {
                    if (automatic) flow.modern.appendHomeIfCurrent(mounted, "automatic-home-owner")
                    else flow.modern.loadHome(append = true)
                }
                withTimeout(10_000) { entered.await() }
                pending.cancel()
                pending.join()
                blockNext = false
                assertSame(mounted, flow.modern.home)
                assertEquals(saved, preferences.getString(sourceId, null))
                val before = requests.size
                flow.modern.loadHome(append = true)
                assertEquals("cursor-expired", flow.modern.failure)
                assertEquals(before, requests.size)
                assertSame(mounted, flow.modern.home)
                assertEquals(saved, preferences.getString(sourceId, null))
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
                assertEquals(listOf("60"), requests.drop(before).map { query(it.url)["fid"] })
                assertTrue(requests.drop(before).all { query(it.url)["page"] == "1" && query(it.url)["typeid"] == null })
                assertEquals(selected, flow.modern.home?.selectedFilters)
                assertEquals(saved, preferences.getString(sourceId, null))
                expectedMounted = null
                val beforeRenewal = requests.size
                verificationRequests += beforeRenewal + 1
                val recoveryOwner = "home-append-renewal"
                flow.modern.loadHome(append = true, recoveryOwnerId = recoveryOwner)
                assertEquals("verification-required", flow.modern.failure)
                resumeHomeRenewal(flow, installed, input, requests, recoveryOwner)
                assertNull(flow.modern.failure)
                assertEquals(2, requests.size - beforeRenewal)
                assertTrue(requests.drop(beforeRenewal).all { query(it.url)["fid"] == "60" && query(it.url)["page"] == "2" })
                assertEquals(3, requireNotNull(flow.modern.home).sections.sumOf { it.items.size })
                assertEquals(selected, flow.modern.home?.selectedFilters)
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally {
                release.complete(Unit)
                flow.close()
                preferences.edit().apply { if (original == null) remove(sourceId) else putString(sourceId, original) }.commit()
            }
        }
    }

    @Test
    fun modernHomeSourceOptionsRejectDisabledAndAbaWhilePullOnlyChangePreservesRead() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val id = installed.manifest.sourceId.value
            val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
            val originalPreference = preferences.getString(id, null)
            preferences.edit().remove(id).commit()
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            var entered = CompletableDeferred<Unit>()
            var release = CompletableDeferred<Unit>()
            var block = false
            val flow = homeFlow(input, requests) {
                if (block) {
                    block = false
                    entered.complete(Unit)
                    withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                }
            }
            try {
                flow.open(installed)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
                val original = requireNotNull(flow.modern.home)
                val primary = original.filters.first()
                val initialPrimary = original.selectedFilters[primary.id] ?: primary.defaultValue
                val otherPrimary = primary.options.first { it.value != initialPrimary }.value
                flow.modern.selectHomePrimary(otherPrimary)
                val retiredTab = requireNotNull(flow.modern.home)
                val cachedCount = requests.size
                flow.modern.selectHomePrimary(initialPrimary)
                assertSame(original, flow.modern.home)
                assertEquals(cachedCount, requests.size)
                block = true
                val unaffected = async { flow.modern.loadHome() }
                withTimeout(10_000) { entered.await() }
                library.setFavoritesPullEnabled(id, false)
                flow.sourceOptionsChanged(id, sourceEnabledChanged = false, favoritesPullChanged = true)
                release.complete(Unit)
                unaffected.await()
                assertNull(flow.modern.failure)
                assertNotSame(original, flow.modern.home)
                val retained = requireNotNull(flow.modern.home)
                val count = requests.size
                flow.modern.pullFavorites()
                assertEquals("favorites-pull-disabled", flow.modern.failure)
                assertEquals(count, requests.size)
                entered = CompletableDeferred(); release = CompletableDeferred(); block = true
                val retired = async { flow.modern.loadHome() }
                withTimeout(10_000) { entered.await() }
                library.setSourceEnabled(id, false)
                library.setSourceEnabled(id, true)
                release.complete(Unit)
                retired.await()
                assertEquals("source-disabled", flow.modern.failure)
                assertSame(retained, flow.modern.home)
                library.setSourceEnabled(id, false)
                flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = false)
                val beforeDisabled = requests.size
                flow.modern.loadHome(); assertEquals("source-disabled", flow.modern.failure)
                flow.modern.checkAccount(); assertEquals("source-disabled", flow.modern.failure)
                flow.modern.pullFavorites(); assertEquals("source-disabled", flow.modern.failure)
                assertEquals(beforeDisabled, requests.size)
                assertNull("Source revision retirement must discard the mounted Home", flow.modern.home)
                assertNull(flow.modern.homeNavigation)
                assertNull(flow.modern.homePrimary)
                library.setSourceEnabled(id, true)
                flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = false)
                assertEquals("Enabling a source never starts a read", beforeDisabled, requests.size)
                assertNull(flow.modern.home)
                assertNull(flow.modern.homeNavigation)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
                assertEquals(initialPrimary, flow.modern.homePrimary)
                flow.modern.selectHomePrimary(otherPrimary)
                assertNull(flow.modern.failure)
                assertNotSame("Availability retirement must discard the old tab snapshot", retiredTab, flow.modern.home)
                assertEquals(otherPrimary, requireNotNull(flow.modern.home).selectedFilters[primary.id])
                assertTrue("An invalidated tab needs fresh admission, not implicit cached acceptance", requests.size > beforeDisabled)
                assertTrue(requests.drop(beforeDisabled).all { query(it.url)["page"] == "1" })
                val freshTab = requireNotNull(flow.modern.home)
                val beforeRetire = requests.size
                flow.modern.retire()
                assertNull(flow.modern.home)
                assertNull(flow.modern.homeNavigation)
                assertNull(flow.modern.homePrimary)
                assertEquals("Retiring a Home owner must not read or resurrect its tabs", beforeRetire, requests.size)
                flow.modern.loadHome()
                assertNull(flow.modern.failure)
                assertNotSame(freshTab, flow.modern.home)
                assertEquals(otherPrimary, requireNotNull(flow.modern.home).selectedFilters[primary.id])
                assertTrue(requests.size > beforeRetire)
            } finally {
                release.complete(Unit)
                flow.close()
                preferences.edit().apply { if (originalPreference == null) remove(id) else putString(id, originalPreference) }.commit()
            }
        }
    }

    private fun replaceYamiboSession(installed: VerifiedHxpPackage, accountId: String, value: String) {
        val credentials = (context.applicationContext as TsuyomiApplication).sourceCredentials
        val binding = SourceGatewayFactory.handoverBinding(installed)
        val id = binding.sourceId
        val generation = requireNotNull(credentials.beginHandover(binding, credentials.handoverState(id).generation))
        val session = org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=$value", "fixture-webview-agent/1",
            cookieInfo = listOf("fixture_session=$value; Domain=bbs.yamibo.com; Path=/; Secure; HttpOnly"))
        assertTrue(org.tsuyomi.core.security.VerifiedBrowserSessionStore(credentials).completeHandover(
            binding, generation, binding.origins.associateWith { origin -> session.takeIf { origin == "https://bbs.yamibo.com" } },
            requiresStableUid = true))
        assertTrue(credentials.commitVerifiedUid(binding, credentials.handoverState(id).generation, accountId))
    }

    @Test
    fun nativeFavoriteOptionsRejectAbaPublicationAndKeepDisabledLocalMirrorWithoutTransport() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val id = installed.manifest.sourceId.value
            val identity = BookIdentity.Remote(id, "86420")
            org.tsuyomi.core.security.VerifiedBrowserSessionStore(context).put(
                org.tsuyomi.core.security.SourceCredentialPartition(id, HttpsOrigin("https://bbs.yamibo.com")),
                org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=pull-option-account", "fixture-webview-agent/1",
                    cookieInfo = listOf("fixture_session=pull-option-account; Domain=bbs.yamibo.com; Path=/; Secure; HttpOnly")))
            var retire: String? = null
            var listedTitle = "Retained complete favorite"
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val wire = FixtureTransport { request ->
                requests += request
                val payload = when (query(request.url)["module"]) {
                    "forumdisplay" -> JSONObject(requireNotNull(input.home).toString(Charsets.UTF_8)).getJSONObject("board49").apply {
                        getJSONObject("Variables").apply {
                            remove("member"); put("member_uid", "2468"); put("member_username", "Controlled pull options")
                        }
                    }
                    "myfavthread" -> {
                        val option = retire.also { retire = null }
                        if (option == "source") { library.setSourceEnabled(id, false); library.setSourceEnabled(id, true) }
                        if (option == "pull") { library.setFavoritesPullEnabled(id, false); library.setFavoritesPullEnabled(id, true) }
                        JSONObject().put("Variables", JSONObject().put("member_uid", "2468").put("member_username", "Controlled pull options")
                            .put("page", "1").put("count", "1").put("perpage", "20").put("list", JSONArray().put(JSONObject()
                                .put("id", identity.remoteBookId).put("uid", "2468").put("favid", "7001").put("title", listedTitle)
                                .put("lastpost", "1761600000").put("dateline", "1761500000"))))
                    }
                    else -> error("Unexpected native option request")
                }
                HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "application/json; charset=utf-8"), payload.toString().toByteArray())
            }
            fun freshFlow(): SourceFlowController {
                lateinit var next: SourceFlowController
                next = controller { pkg ->
                    val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                        nativeReadLease = { operation, remote, chapter -> next.modern.nativeReadLease(pkg, operation, remote, chapter) })
                    ExtensionSourceFlowSession(client, { throw AssertionError("Native options must not open browser verification") },
                        SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
                }
                return next
            }
            var flow = freshFlow()
            try {
                flow.open(installed); flow.modern.pullFavorites(); assertNull(flow.modern.failure)
                val baseline = requireNotNull(flow.modern.libraryMirrorSnapshot(id))
                assertEquals(listOf(identity), baseline.books.map { it.book.identity })
                listedTitle = "Late result must not replace retained mirror"
                for (option in listOf("source", "pull")) {
                    retire = option
                    flow.modern.pullFavorites()
                    assertEquals(if (option == "source") "source-disabled" else "favorites-pull-disabled", flow.modern.failure)
                    val retained = requireNotNull(flow.modern.libraryMirrorSnapshot(id))
                    assertEquals(baseline, retained)
                }
                library.setFavoritesPullEnabled(id, false)
                flow.sourceOptionsChanged(id, sourceEnabledChanged = false, favoritesPullChanged = true)
                val count = requests.size
                flow.modern.pullFavorites()
                assertEquals("favorites-pull-disabled", flow.modern.failure)
                assertEquals(count, requests.size)
                library.setSourceEnabled(id, false)
                flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = false)
                flow.modern.restoreFavorites()
                assertEquals("Local hydration does not own the preceding network action's failure",
                    "favorites-pull-disabled", flow.modern.failure)
                assertEquals(baseline, flow.modern.libraryMirrorSnapshot(id))
                assertEquals("Disabled local mirror restore cannot perform an account or favorites request", count, requests.size)
                assertEquals("Retained complete favorite", flow.modern.favorites.single().title)
                flow.close()
                flow = freshFlow()
                flow.open(installed)
                assertFalse("Fresh controller has no live account observation", flow.modern.authenticated)
                flow.modern.restoreFavorites()
                assertNull(flow.modern.failure)
                assertEquals("Disabled fresh controller must restore the exact same-credential retained mirror",
                    baseline.books.map { it.book.identity }, flow.modern.favorites.map { it.identity })
                assertEquals("Retained complete favorite", flow.modern.favorites.single().title)
                assertEquals(baseline, flow.modern.libraryMirrorSnapshot(id))
                assertFalse("Local saved-data restoration is not fresh website authentication", flow.modern.authenticated)
                assertNull(flow.modern.accountName)
                assertEquals("Cold disabled restoration cannot issue account, favorites or Detail requests", count, requests.size)
                replaceYamiboSession(installed, "2469", "different-pull-account")
                flow.close()
                flow = freshFlow()
                flow.open(installed)
                flow.modern.restoreFavorites()
                assertTrue("Replacement credentials must never adopt the previous account's retained mirror", flow.modern.favorites.isEmpty())
                assertNull(flow.modern.libraryMirrorSnapshot(id))
                assertEquals(count, requests.size)
                library.setSourceEnabled(id, true); library.setFavoritesPullEnabled(id, true)
                flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = true)
                assertEquals(count, requests.size)
            } finally { flow.close() }
        }
    }

    @Test
    fun nativeUnresolvedTargetReadStopsAtObservedPageWithoutPublishingPartialMirrorOrSettlingOtherLedger() = runBlocking {
        val input = externalProvider(needHome = true)
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val sourceId = installed.manifest.sourceId.value
            val accountId = "2468"
            org.tsuyomi.core.security.VerifiedBrowserSessionStore(context).put(
                org.tsuyomi.core.security.SourceCredentialPartition(sourceId, HttpsOrigin("https://bbs.yamibo.com")),
                org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=target-read-account", "fixture-webview-agent/1",
                    cookieInfo = listOf("fixture_session=target-read-account; Domain=bbs.yamibo.com; Path=/; Secure; HttpOnly")))
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            var pages = listOf(listOf("86420", "86421"))
            var failPage: Int? = null
            var uncertainPage: Int? = null
            var beforePage: (suspend () -> Unit)? = null
            // Resolve the actual post-admission partition, not an inferred UID from fixture HTML.
            val owner by lazy { SourceGatewayFactory.durableOwner(context, installed) }
            val unresolved = org.tsuyomi.shared.librarydomain.RemoteReconciliationState.UNRESOLVED
            val inFlight = org.tsuyomi.shared.librarydomain.RemoteReconciliationState.IN_FLIGHT
            fun summary(bookId: String) = SourceBookSummary(BookIdentity.Remote(sourceId, bookId), "Listed $bookId", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=$bookId")
            suspend fun seed(bookId: String, state: org.tsuyomi.shared.librarydomain.RemoteReconciliationState = unresolved): String {
                val identity = BookIdentity.Remote(sourceId, bookId)
                val book = library.book(identity) ?: org.tsuyomi.shared.librarydomain.LibraryBook(identity, "Listed $bookId",
                    SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME, canonicalUrl = summary(bookId).canonicalUrl)
                val id = library.beginRemoteMutation(org.tsuyomi.core.database.RemoteMutationRequest(book,
                    operation = "ADD", packageDigest = installed.packageSha256, packageVersion = installed.manifest.version.original,
                    capabilitySetFingerprint = requireNotNull(installed.effectiveGrantFingerprint),
                    registryGeneration = requireNotNull(library.sourceAvailability(sourceId)).generation, startedAt = SOURCE_FLOW_TEST_TIME,
                    pinLocalBook = false, credentialAuthority = SourceGatewayFactory.searchCredentialAuthority(context, installed),
                    credentialStorageRevision = SourceGatewayFactory.credentialStorageRevision(context, installed), accountId = accountId,
                    writeIdentityMode = installed.sourcePolicy?.favorites?.writeIdentity?.mode ?: "stable-site-account", durableOwner = owner))
                assertTrue(library.transitionRemoteMutation(id, org.tsuyomi.shared.librarydomain.RemoteReconciliationState.PENDING_USER_ACTION,
                    inFlight, SOURCE_FLOW_TEST_TIME))
                if (state == unresolved) assertTrue(library.transitionRemoteMutation(id, inFlight, unresolved, SOURCE_FLOW_TEST_TIME))
                return id
            }
            val wire = FixtureTransport { request ->
                requests += request
                assertEquals("Reconciliation can only read website state", NetworkMethod.GET, request.method)
                val parameters = query(request.url)
                val payload = when (parameters["module"]) {
                    "forumdisplay" -> JSONObject(requireNotNull(input.home).toString(Charsets.UTF_8)).getJSONObject("board49").apply {
                        getJSONObject("Variables").apply { remove("member"); put("member_uid", accountId); put("member_username", "Target reader") }
                    }
                    "myfavthread" -> {
                        val page = requireNotNull(parameters["page"]).toInt()
                        val hook = beforePage.also { beforePage = null }
                        hook?.invoke()
                        if (page == failPage) throw HostNetworkException(HostNetworkError.TRANSPORT)
                        val rows = pages.getOrNull(page - 1) ?: error("Unexpected later favorite page $page")
                        JSONObject().put("Variables", JSONObject().put("member_uid", accountId).put("member_username", "Target reader")
                            .put("page", page.toString()).put("count", (pages.size * 2).toString()).put("perpage", "2")
                            .put("list", JSONArray().apply { rows.forEachIndexed { index, bookId ->
                                if (page == uncertainPage && index == 1) put(JSONObject().put("favid", "omitted-record").put("title", "Unidentifiable row"))
                                else put(JSONObject().put("id", bookId).put("uid", accountId)
                                    .put("favid", (bookId.toInt() + 70000).toString()).put("title", "Listed $bookId")
                                    .put("lastpost", "1761600000").put("dateline", "1761500000"))
                            } }))
                    }
                    else -> error("Unexpected target-read request: ${request.url.path}")
                }
                HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "application/json; charset=utf-8"), payload.toString().toByteArray())
            }
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("Target reconciliation must not open browser verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            fun observedPages(start: Int) = requests.drop(start).filter { query(it.url)["module"] == "myfavthread" }
                .map { query(it.url)["page"]!!.toInt() }
            try {
                flow.open(installed)
                flow.modern.pullFavorites()
                assertNull(flow.modern.failure)
                val baseline = requireNotNull(flow.modern.libraryMirrorSnapshot(sourceId))
                val visible = flow.modern.favorites.toList()
                val observedAt = baseline.binding.updatedAtEpochSecond
                val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
                suspend fun assertCompleteMirrorRetained() {
                    assertEquals(baseline, flow.modern.libraryMirrorSnapshot(sourceId))
                    assertEquals(visible, flow.modern.favorites)
                    assertEquals(observedAt, flow.modern.favoritesObservedAt?.epochSecond)
                }
                val target = seed("86420")
                val unrelated = seed("86421")
                pages = listOf(listOf("86420", "86430"), listOf("86431", "86432"), listOf("86433", "86434"))
                failPage = 2
                var start = requests.size
                assertEquals(RemoteMutationUiResult.CurrentStateObserved, flow.modern.reconcileFavorite(summary("86420"), policy))
                assertNull(flow.modern.failure)
                assertEquals(listOf(1), observedPages(start))
                assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(target))
                assertEquals("UNRESOLVED", reconciliationState(unrelated))
                assertNull("Partial readback cannot import unrelated page metadata", library.book(BookIdentity.Remote(sourceId, "86430")))
                assertCompleteMirrorRetained()

                val later = seed("86422")
                pages = listOf(listOf("86430", "86431"), listOf("86422", "86432"), listOf("86433", "86434"))
                failPage = 3
                start = requests.size
                assertEquals(RemoteMutationUiResult.CurrentStateObserved, flow.modern.reconcileFavorite(summary("86422"), policy))
                assertEquals(listOf(1, 2), observedPages(start))
                assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(later))
                assertEquals("UNRESOLVED", reconciliationState(unrelated))
                assertCompleteMirrorRetained()

                val missing = seed("86423")
                failPage = 2
                start = requests.size
                assertTrue(flow.modern.reconcileFavorite(summary("86423"), policy) is RemoteMutationUiResult.Failure)
                assertEquals("A transient retry may repeat the failed page without proving another page or absence",
                    setOf(1, 2), observedPages(start).toSet())
                assertEquals("UNRESOLVED", reconciliationState(missing))
                assertCompleteMirrorRetained()

                val revised = seed("86424")
                val prior = requireNotNull(library.bookReconciliation(sourceId, "86424", owner))
                pages = listOf(listOf("86424", "86430"), listOf("86431", "86432"))
                beforePage = {
                    // Simulate the same unresolved row being revised during readback. Replaying
                    // UNRESOLVED -> IN_FLIGHT is not a legal operation on an accepted intent.
                    withContext(Dispatchers.IO) {
                        database.openHelper.writableDatabase.execSQL(
                            "UPDATE remote_library_reconciliation SET revision = revision + 1 WHERE id = ? AND state = 'UNRESOLVED'",
                            arrayOf(revised),
                        )
                    }
                }
                start = requests.size
                assertEquals(RemoteMutationUiResult.Unresolved, flow.modern.reconcileFavorite(summary("86424"), policy))
                assertEquals(listOf(1), observedPages(start))
                val newer = requireNotNull(library.bookReconciliation(sourceId, "86424", owner))
                assertEquals(prior.id, newer.id)
                assertTrue(newer.revision > prior.revision)
                assertEquals(unresolved, newer.state)
                assertCompleteMirrorRetained()

                val newlyUnresolved = seed("86425", inFlight)
                pages = listOf(listOf("86425", "86430"), listOf("86431", "86432"))
                beforePage = { assertTrue(library.transitionRemoteMutation(newlyUnresolved, inFlight, unresolved, SOURCE_FLOW_TEST_TIME.plusSeconds(3))) }
                start = requests.size
                assertEquals(RemoteMutationUiResult.Unresolved, flow.modern.reconcileFavorite(summary("86425"), policy))
                assertEquals(listOf(1), observedPages(start))
                assertEquals("UNRESOLVED", reconciliationState(newlyUnresolved))
                assertEquals("UNRESOLVED", reconciliationState(unrelated))
                assertCompleteMirrorRetained()
                val count = requests.size
                flow.modern.restoreFavorites()
                assertNull(flow.modern.failure)
                assertEquals(count, requests.size)
                assertCompleteMirrorRetained()

                val uncertainMissing = seed("86426")
                pages = listOf(listOf("86430", "86431"), listOf("86432", "86433"))
                uncertainPage = 1; failPage = null
                start = requests.size
                assertTrue(flow.modern.reconcileFavorite(summary("86426"), policy) is RemoteMutationUiResult.Failure)
                assertEquals(listOf(1, 2), observedPages(start))
                assertEquals("UNRESOLVED", reconciliationState(uncertainMissing))
                assertCompleteMirrorRetained()

                val sparsePositive = seed("86435")
                pages = listOf(listOf("86435"), listOf("86432", "86433"))
                failPage = 2
                start = requests.size
                assertEquals(RemoteMutationUiResult.CurrentStateObserved, flow.modern.reconcileFavorite(summary("86435"), policy))
                assertEquals(listOf(1), observedPages(start))
                assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(sparsePositive))
                assertEquals("UNRESOLVED", reconciliationState(uncertainMissing))
                assertCompleteMirrorRetained()

                val positiveWithOmittedPeer = seed("86427")
                pages = listOf(listOf("86427", "86431"), listOf("86432", "86433"))
                failPage = 2
                start = requests.size
                assertEquals(RemoteMutationUiResult.CurrentStateObserved, flow.modern.reconcileFavorite(summary("86427"), policy))
                assertEquals(listOf(1), observedPages(start))
                assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(positiveWithOmittedPeer))
                assertEquals("UNRESOLVED", reconciliationState(uncertainMissing))
                assertCompleteMirrorRetained()

                val positiveAfterOmittedPage = seed("86428")
                pages = listOf(listOf("86430", "86431"), listOf("86428", "86432"), listOf("86433", "86434"))
                failPage = 3
                start = requests.size
                assertEquals(RemoteMutationUiResult.CurrentStateObserved, flow.modern.reconcileFavorite(summary("86428"), policy))
                assertEquals(listOf(1, 2), observedPages(start))
                assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(positiveAfterOmittedPage))
                assertEquals("UNRESOLVED", reconciliationState(uncertainMissing))
                assertCompleteMirrorRetained()

                val mirroredPositive = seed("86429")
                pages = listOf(listOf("86429", "86431"), listOf("86432", "86433"))
                failPage = null
                start = requests.size
                flow.modern.pullFavorites()
                assertNull(flow.modern.failure)
                assertEquals(listOf(1, 2), observedPages(start))
                val positiveRows = (visible.map { it.identity.remoteBookId } + listOf("86429", "86432", "86433")).toSet()
                assertEquals(positiveRows, flow.modern.favorites.map { it.identity.remoteBookId }.toSet())
                assertEquals("Ordinary incomplete pulls publish positives, not reconciliation evidence",
                    "UNRESOLVED", reconciliationState(mirroredPositive))
                assertEquals("UNRESOLVED", reconciliationState(uncertainMissing))
                assertEquals("UNRESOLVED", reconciliationState(unrelated))
                assertEquals("UNRESOLVED", reconciliationState(missing))
                assertEquals("UNRESOLVED", reconciliationState(revised))
                assertEquals("UNRESOLVED", reconciliationState(newlyUnresolved))
                val completeAfterOmittedRows = requireNotNull(flow.modern.libraryMirrorSnapshot(sourceId))
                assertEquals(positiveRows.map { BookIdentity.Remote(sourceId, it) }.toSet(),
                    completeAfterOmittedRows.books.map { it.book.identity }.toSet())
                val validRows = flow.modern.favorites.toList()
                val afterOmittedCount = requests.size
                flow.modern.restoreFavorites()
                assertNull(flow.modern.failure)
                assertEquals(afterOmittedCount, requests.size)
                assertEquals(validRows, flow.modern.favorites)
                assertEquals(completeAfterOmittedRows, flow.modern.libraryMirrorSnapshot(sourceId))
                start = requests.size
                assertEquals(RemoteMutationUiResult.CurrentStateObserved, flow.modern.reconcileFavorite(summary("86429"), policy))
                assertEquals(listOf(1), observedPages(start))
                assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(mirroredPositive))
                assertEquals("UNRESOLVED", reconciliationState(uncertainMissing))

                uncertainPage = null
                pages = listOf(listOf("86430", "86431"))
                start = requests.size
                assertEquals(RemoteMutationUiResult.CurrentStateObserved, flow.modern.reconcileFavorite(summary("86426"), policy))
                assertEquals(listOf(1), observedPages(start))
                assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(uncertainMissing))
                assertEquals(completeAfterOmittedRows, flow.modern.libraryMirrorSnapshot(sourceId))
                assertEquals(validRows, flow.modern.favorites)
                assertTrue(library.libraryEntries().isEmpty())
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally { flow.close() }
        }
    }

    @Test
    fun signedNativeFavoriteOptionsFencePhysicalAcceptanceButPreserveMandatorySettlement() = runBlocking {
        val base = externalProvider(needHome = true)
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Signed native-write archive requires forumWriteArchive and forumWriteArchiveSha256", args.containsKey("forumWriteArchive"))
        val archive = File(requireNotNull(args.getString("forumWriteArchive"))).readBytes()
        val expected = requireNotNull(args.getString("forumWriteArchiveSha256"))
        require(sha256(archive) == expected)
        val members = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "index.mjs" || entry.name == SourcePolicyV1.ASSET_PATH) members[entry.name] = zip.readBytes()
            }
        }
        val input = base.copy(archive = archive, archiveSha256 = expected,
            module = requireNotNull(members["index.mjs"]), policy = requireNotNull(members[SourcePolicyV1.ASSET_PATH]))
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            assertTrue(installed.publisherIdentity is org.tsuyomi.source.extensionmanager.HxpPublisherIdentity.Signed)
            assertTrue("The original signed fixture must carry its approved native ADD grant", "remote-library:write:add" in installed.effectiveCapabilities)
            val id = installed.manifest.sourceId.value
            val initialOptions = requireNotNull(library.sourceRemotePolicy(id))
            assertTrue("Fresh native installation must materialize default-on source options", initialOptions.sourceEnabled && initialOptions.favoritesPullEnabled)
            assertEquals(0L, initialOptions.sourceEnabledRevision)
            assertEquals(0L, initialOptions.favoritesPullRevision)
            val identity = BookIdentity.Remote(id, "86420")
            val book = SourceBookSummary(identity, "Controlled native favorite", null, null, "https://bbs.yamibo.com/thread-86420-1-1.html")
            org.tsuyomi.core.security.VerifiedBrowserSessionStore(context).put(
                org.tsuyomi.core.security.SourceCredentialPartition(id, HttpsOrigin("https://bbs.yamibo.com")),
                org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=option-account", "fixture-webview-agent/1",
                    cookieInfo = listOf("fixture_session=option-account; Domain=bbs.yamibo.com; Path=/; Secure; HttpOnly")))
            var present = false
            var desiredPresent = true
            var includePeer = false
            var accountId = "2468"
            var mutations = 0
            var listReads = 0
            var requests = 0
            var acceptFirst = false
            var reachedHandoff = CompletableDeferred<Unit>()
            var release = CompletableDeferred<Unit>()
            suspend fun respond(request: HostHttpRequest): HostHttpResponse {
                require(request.url.host == "bbs.yamibo.com")
                requests++
                val parameters = query(request.url)
                val payload = if (request.method == NetworkMethod.POST) {
                    require(parameters["ac"] == "favorite")
                    mutations++; present = desiredPresent
                    "<html><body>Controlled mutation response; not success evidence</body></html>"
                } else when (parameters["module"]) {
                    "profile" -> JSONObject().put("Variables", JSONObject()
                        .put("member_uid", accountId).put("member_username", "Controlled option account")).toString()
                    "myfavthread" -> {
                        listReads++
                        JSONObject().put("Variables", JSONObject().put("member_uid", accountId).put("member_username", "Controlled option account")
                            .put("formhash", "controlled-formhash").put("page", "1").put("count", ((if (present) 1 else 0) + (if (includePeer) 1 else 0)).toString()).put("perpage", "20")
                            .put("list", JSONArray().apply {
                                if (present) put(JSONObject().put("id", identity.remoteBookId).put("uid", accountId)
                                    .put("favid", "7001").put("title", book.title).put("lastpost", "1761600000").put("dateline", "1761500000"))
                                if (includePeer) put(JSONObject().put("id", "86421").put("uid", accountId)
                                    .put("favid", "7002").put("title", "Unrelated retained favorite").put("lastpost", "1761600000").put("dateline", "1761500000"))
                            })).toString()
                    }
                    else -> error("Unexpected controlled native request")
                }
                return HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to
                    if (request.method == NetworkMethod.POST) "text/html; charset=utf-8" else "application/json; charset=utf-8"), payload.toByteArray())
            }
            val wire = object : HostHttpTransport, HostNativeSingleHandoffTransport {
                override suspend fun execute(request: HostHttpRequest) = respond(request)
                override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
                    if (request.method != NetworkMethod.POST) {
                        requireNotNull(request.nativeAcceptance).invoke()
                        return respond(request)
                    }
                    if (acceptFirst) requireNotNull(request.nativeAcceptance).invoke()
                    reachedHandoff.complete(Unit)
                    release.await()
                    if (!acceptFirst) requireNotNull(request.nativeAcceptance).invoke()
                    return respond(request)
                }
            }
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, remote, chapter -> flow.modern.nativeReadLease(pkg, operation, remote, chapter) },
                    favoriteWriteAdmission = { lease -> flow.modern.admitFavoriteWrite(pkg, lease) })
                ExtensionSourceFlowSession(client, { throw AssertionError("Native mutation must not open browser verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            try {
                flow.open(installed)
                flow.modern.checkAccount(); assertNull(flow.modern.failure)
                val authorizedPolicy = requireNotNull(library.sourceRemotePolicy(id))
                // Exercise the real root-drag preparation boundary, not a forwarding callback:
                // prepare while enabled, queue across a persisted off/on cycle, then invoke.
                val rootInstaller = SourceInstallController(context, library).also { it.restoreInstalled() }
                assertEquals("Restoring the same publisher and grant retains source options",
                    authorizedPolicy, library.sourceRemotePolicy(id))
                assertEquals(authorizedPolicy, rootInstaller.sourcePolicies[id])
                val rootViewModels = ViewModelStore()
                val rootNavigation = NavHostController(context).apply {
                    setViewModelStore(rootViewModels)
                    navigatorProvider.addNavigator(ComposeNavigator())
                    graph = createGraph(startDestination = Routes.Library) {
                        composable(Routes.Library) {}; composable(Routes.Detail) {}
                    }
                }
                val rootCovers = SourceCoverCache(context)
                try {
                    val rootOwner = SourceRouteOwner(rootInstaller, flow, rootCovers, rootNavigation, {}, library, {})
                    library.addToLibrary(org.tsuyomi.shared.librarydomain.LibraryBook(identity, book.title,
                        SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME, canonicalUrl = book.canonicalUrl))
                    val retainedProgress = org.tsuyomi.shared.librarydomain.ReadingProgress(identity,
                        ReaderLocator(org.tsuyomi.shared.locator.DocumentIdentity(identity, "root-retained"),
                            blockId = "retained-paragraph", characterOffset = 3, chapterProgress = 0.4,
                            capturedAt = SOURCE_FLOW_TEST_TIME))
                    library.saveProgress(retainedProgress)
                    library.setRating(identity, 4)
                    val retainedEntry = requireNotNull(library.libraryEntry(identity))
                    val destination = org.tsuyomi.feature.library.LibraryDropDestination.RemoteMirror(id, null, "Website favorites")
                    val origin = rootNavigation.currentBackStackEntry
                    val requestsBeforePreparation = requests
                    val prepared = rootOwner.prepareRemoteDestination(retainedEntry, destination)
                    assertEquals("Synchronous root preparation must not issue a request", requestsBeforePreparation, requests)
                    rootOwner.setSourceOption(id, false, favoritesPull = false)
                    rootOwner.setSourceOption(id, true, favoritesPull = false)
                    assertEquals("Off/on itself must not dispatch root work", requestsBeforePreparation, requests)
                    assertNotNull("A prepared root intent cannot revive across source ABA", prepared())
                    assertEquals("Retired root continuation must not perform even a fresh account read", requestsBeforePreparation, requests)
                    assertSame("Retired root continuation must not navigate", origin, rootNavigation.currentBackStackEntry)
                    assertNull("Retired root continuation must not hand Detail a new native intent", flow.takeFavoriteAction(identity, true))
                    assertEquals(retainedEntry, library.libraryEntry(identity))
                    assertEquals(retainedProgress, library.progress(identity))
                    assertTrue(requireNotNull(library.sourceRemotePolicy(id)).sourceEnabled)

                    // Positive control: a new explicit drag admits the current account and reaches
                    // Detail without writing. Valid account evidence may be reused under its original authority.
                    val fresh = rootOwner.prepareRemoteDestination(retainedEntry, destination)
                    assertEquals(requestsBeforePreparation, requests)
                    assertNull("Fresh root preparation must remain usable", fresh())
                    assertNull(flow.modern.failure)
                    assertTrue(flow.modern.authenticated)
                    assertEquals("authenticated", flow.modern.accountState)
                    assertEquals("Controlled option account", flow.modern.accountName)
                    assertNull("Fresh root remains an available website destination", rootOwner.remoteDestinationUnavailableReason(installed))
                    assertEquals(Routes.Detail, rootNavigation.currentDestination?.route)
                    assertEquals(identity, flow.selectedBook?.identity)
                    val freshIntent = requireNotNull(flow.takeFavoriteAction(identity, true))
                    assertEquals(id, freshIntent.sourceId)
                    assertEquals(identity.remoteBookId, freshIntent.bookId)
                    assertEquals(accountId, freshIntent.accountId)
                    assertTrue(freshIntent.desiredPresent)
                    assertEquals(installed.packageSha256, freshIntent.packageSha256)
                    assertEquals(installed.effectiveGrantFingerprint, freshIntent.effectiveGrantFingerprint)
                    assertTrue(freshIntent.matchesCredentialAuthority(SourceGatewayFactory.searchCredentialAuthority(context, installed)))
                    assertEquals(0, mutations)
                    assertEquals(retainedEntry, library.libraryEntry(identity))
                    assertEquals(retainedProgress, library.progress(identity))
                    assertTrue(rootNavigation.popBackStack())
                } finally { rootCovers.clear(); rootViewModels.clear() }
                for (acceptedBeforeDisable in listOf(false, true)) {
                    acceptFirst = acceptedBeforeDisable
                    val actionOptions = requireNotNull(library.sourceRemotePolicy(id))
                    reachedHandoff = CompletableDeferred(); release = CompletableDeferred()
                    val lease = requireNotNull(flow.modern.captureFavoriteAction(installed, book, true, actionOptions))
                    val readsBefore = listReads
                    val pending = async { flow.modern.setFavorite(book, true, lease) }
                    withTimeout(10_000) { reachedHandoff.await() }
                    val readsAtHandoff = listReads
                    val queued = if (!acceptedBeforeDisable) {
                        val queuedLease = requireNotNull(flow.modern.captureFavoriteAction(installed, book, true, actionOptions))
                        listOf(
                            async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { flow.modern.setFavorite(book, true, queuedLease) },
                            async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { flow.modern.reconcileFavorite(book, actionOptions) },
                        )
                    } else emptyList()
                    val requestsAtHandoff = requests
                    library.setSourceEnabled(id, false)
                    library.setFavoritesPullEnabled(id, false)
                    flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = true)
                    if (!acceptedBeforeDisable) {
                        library.setSourceEnabled(id, true)
                        library.setFavoritesPullEnabled(id, true)
                        flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = true)
                    }
                    release.complete(Unit)
                    val result = withTimeout(10_000) { pending.await() }
                    queued.forEach { queuedAction ->
                        assertEquals("Queued old native intent must reject source ABA before account or favorites reads",
                            RemoteMutationUiResult.Failure("source-disabled"), withTimeout(10_000) { queuedAction.await() })
                    }
                    val record = requireNotNull(library.bookReconciliation(id, identity.remoteBookId,
                        SourceGatewayFactory.durableOwner(context, installed)))
                    if (acceptedBeforeDisable) {
                        assertEquals(RemoteMutationUiResult.Confirmed, result)
                        assertEquals(org.tsuyomi.shared.librarydomain.RemoteReconciliationState.CONFIRMED, record.state)
                        assertEquals(1, mutations)
                        assertEquals("Only bounded mandatory verification follows acceptance; no new full pull", readsAtHandoff + 1, listReads)
                    } else {
                        assertTrue(result is RemoteMutationUiResult.Failure || result == RemoteMutationUiResult.Cancelled)
                        assertEquals(org.tsuyomi.shared.librarydomain.RemoteReconciliationState.CANCELLED, record.state)
                        assertEquals(0, mutations)
                        assertEquals(readsAtHandoff, listReads)
                        assertEquals(requestsAtHandoff, requests)
                    }
                    assertTrue(readsAtHandoff > readsBefore)
                    library.setSourceEnabled(id, true)
                    library.setFavoritesPullEnabled(id, true)
                    flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = true)
                    assertEquals("Re-enable cannot trigger another favorites read", if (acceptedBeforeDisable) readsAtHandoff + 1 else readsAtHandoff, listReads)
                    if (!acceptedBeforeDisable) {
                        val currentOptions = requireNotNull(library.sourceRemotePolicy(id))
                        assertTrue(currentOptions.sourceEnabledRevision > actionOptions.sourceEnabledRevision)
                        val readsBeforeStaleCapture = listReads
                        val writesBeforeStaleCapture = mutations
                        val requestsBeforeStaleCapture = requests
                        val delayedLease = flow.modern.captureFavoriteAction(installed, book, true, actionOptions)
                        if (delayedLease != null) assertEquals("Delayed direct capture must retain its original pre-ABA policy revision",
                            RemoteMutationUiResult.Failure("source-disabled"), flow.modern.setFavorite(book, true, delayedLease))
                        assertEquals("A stale captured policy cannot mint a fresh account/pull epoch", readsBeforeStaleCapture, listReads)
                        assertEquals("A delayed stale policy cannot perform any native request", requestsBeforeStaleCapture, requests)
                        assertEquals("A stale captured policy cannot dispatch a mutation", writesBeforeStaleCapture, mutations)
                    }
                }
                // A confirmed target is not an incomplete replacement mirror or a background pull.
                assertTrue("The signed input must support the opposing explicit action", "remote-library:write:remove" in installed.effectiveCapabilities)
                includePeer = true
                present = false
                flow.prepareBook(book)
                flow.modern.pullFavorites()
                assertNull(flow.modern.failure)
                val mirrorBefore = requireNotNull(flow.modern.libraryMirrorSnapshot(id))
                assertEquals(listOf("86421"), mirrorBefore.books.map { (it.book.identity as BookIdentity.Remote).remoteBookId })
                val detail = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                suspend fun act(desired: Boolean, changed: Boolean) {
                    desiredPresent = desired
                    val lease = requireNotNull(flow.modern.captureFavoriteAction(installed, book, desired,
                        requireNotNull(library.sourceRemotePolicy(id))))
                    val readsBefore = listReads
                    val writesBefore = mutations
                    val mirrorBeforeAction = requireNotNull(flow.modern.libraryMirrorSnapshot(id))
                    if (desired) detail.addBookToWebsite(book, lease) else detail.removeSelectedBookFromWebsite(lease)
                    assertEquals(org.tsuyomi.feature.book.DetailMutationPhase.SUCCESS, detail.mutation?.phase)
                    assertEquals(desired, detail.favoritePresence(installed, identity))
                    assertEquals("Both Detail consumers must use the same target", desired, flow.modern.favoritePresence(installed, identity))
                    assertEquals(changed, flow.modern.confirmedFavoriteChanged(installed, identity))
                    assertEquals("Only mandatory state, declared preflight and independent verification may read favorites", readsBefore + if (changed) 3 else 1, listReads)
                    assertEquals(writesBefore + if (changed) 1 else 0, mutations)
                    val updated = requireNotNull(flow.modern.libraryMirrorSnapshot(id))
                    assertEquals("Only the verified target changes membership", if (desired) 1 else 0,
                        updated.books.count { it.book.identity == identity })
                    assertEquals("A target result cannot drop or rewrite unrelated mirror rows",
                        mirrorBeforeAction.copy(books = mirrorBeforeAction.books.filterNot { it.book.identity == identity }),
                        updated.copy(books = updated.books.filterNot { it.book.identity == identity }))
                    assertEquals(if (changed) null else if (desired) org.tsuyomi.feature.book.DetailMutationReason.ALREADY_PRESENT
                        else org.tsuyomi.feature.book.DetailMutationReason.ALREADY_ABSENT, detail.mutation?.reason)
                }
                act(true, true)
                act(true, false)
                act(false, true)
                act(false, false)
                act(true, true)
                // A later full read replaces the target rather than allowing an old receipt to win.
                present = false
                flow.modern.pullFavorites()
                assertNull(flow.modern.failure)
                assertEquals(false, detail.favoritePresence(installed, identity))
                assertNull(flow.modern.confirmedFavoriteChanged(installed, identity))
                act(true, true)
                val beforeLocalRestore = requests
                lateinit var recreated: SourceFlowController
                recreated = controller { pkg ->
                    val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                        nativeReadLease = { operation, remote, chapter -> recreated.modern.nativeReadLease(pkg, operation, remote, chapter) },
                        favoriteWriteAdmission = { lease -> recreated.modern.admitFavoriteWrite(pkg, lease) })
                    ExtensionSourceFlowSession(client, { throw AssertionError("Local display restore must not verify") },
                        SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
                }
                recreated.use {
                    it.open(installed)
                    it.prepareBook(book)
                    assertEquals(true, it.modern.favoritePresence(installed, identity))
                    assertFalse("Stored membership does not install live account/write readiness", it.modern.authenticated)
                }
                assertEquals("Controller/process restoration reads display knowledge without network", beforeLocalRestore, requests)
                flow.prepareChapter(org.tsuyomi.shared.sourcecontract.SourceChapter("unread-chapter", "Another chapter",
                    "https://bbs.yamibo.com/thread-86420-2-1.html"))
                assertEquals("Selecting another chapter does not expire confirmed membership", true, detail.favoritePresence(installed, identity))
                val other = book.copy(identity = BookIdentity.Remote(id, "86422"), title = "Another selection")
                flow.prepareBook(other)
                flow.prepareBook(book)
                assertNull("Selection ABA cannot revive a target", flow.modern.confirmedFavoriteChanged(installed, identity))
                assertEquals("Book navigation cannot reveal the older opposite complete snapshot", true, detail.favoritePresence(installed, identity))
                act(true, false)
                val beforeSettings = requests
                library.setFavoritesPullEnabled(id, false)
                flow.sourceOptionsChanged(id, sourceEnabledChanged = false, favoritesPullChanged = true)
                library.setFavoritesPullEnabled(id, true)
                flow.sourceOptionsChanged(id, sourceEnabledChanged = false, favoritesPullChanged = true)
                assertEquals(beforeSettings, requests)
                assertNull("Settings ABA cannot revive a target", flow.modern.confirmedFavoriteChanged(installed, identity))
                act(true, false)
                detail.dispose()
                assertNull(detail.favoritePresence(installed, identity))
                assertNull("Retired Detail cannot leave a live target in the controller", flow.modern.confirmedFavoriteChanged(installed, identity))
                val replacementDetail = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                val replacementLease = requireNotNull(flow.modern.captureFavoriteAction(installed, book, true,
                    requireNotNull(library.sourceRemotePolicy(id))))
                replacementDetail.addBookToWebsite(book, replacementLease)
                assertEquals(true, replacementDetail.favoritePresence(installed, identity))
                val staleAccountLease = requireNotNull(flow.modern.captureFavoriteAction(installed, book, false,
                    requireNotNull(library.sourceRemotePolicy(id))))
                accountId = "2469"
                flow.modern.checkAccount()
                val credentials = (context.applicationContext as TsuyomiApplication).sourceCredentials
                assertEquals(org.tsuyomi.core.security.SourceCredentialHandoverKind.REVERIFICATION_REQUIRED,
                    credentials.handoverState(id).kind)
                assertNull("A conflicting UID retires the previous target", replacementDetail.favoritePresence(installed, identity))
                assertNull(flow.modern.captureFavoriteAction(installed, book, true, requireNotNull(library.sourceRemotePolicy(id))))
                replacementDetail.dispose()

                // A different UID in an existing session cannot switch owners. Admit a fresh login first.
                replaceYamiboSession(installed, accountId, "second-account")
                assertTrue(flow.reopenWithStoredCredentials())
                flow.prepareBook(book)
                flow.modern.checkAccount()
                assertNull(flow.modern.failure)
                val requestsBeforeStaleIntent = requests
                val stale = flow.modern.setFavorite(book, false, staleAccountLease)
                assertTrue(stale is RemoteMutationUiResult.Failure || stale == RemoteMutationUiResult.Cancelled)
                assertEquals("An old account action cannot target the replacement account", requestsBeforeStaleIntent, requests)
                val newDetail = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                val newAccountLease = requireNotNull(flow.modern.captureFavoriteAction(installed, book, true,
                    requireNotNull(library.sourceRemotePolicy(id))))
                newDetail.addBookToWebsite(book, newAccountLease)
                assertEquals(true, newDetail.favoritePresence(installed, identity))
                val beforeReplacement = requests
                replaceYamiboSession(installed, accountId, "replaced-account")
                assertNull("Cookie replacement retires the verified target without a new request", newDetail.favoritePresence(installed, identity))
                assertEquals(beforeReplacement, requests)
                newDetail.dispose()
            } finally { release.complete(Unit); flow.close() }
        }
    }

    @Test
    fun nativeFavoriteListedRevisionMarksPersistAcrossPullRestoreAndLocalCopyWithoutWebsiteWrites() {
        val input = externalProvider()
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
        val unselectedBook = BookIdentity.Remote(book.sourceId, "86421")
        val extraBooks = (86422..86437).map { BookIdentity.Remote(book.sourceId, it.toString()) }
        val mirrorIdentities = listOf(book, unselectedBook) + extraBooks
        var omitSecond = false
        fun extraTitle(index: Int) = "网站收藏书籍 ${index.toString().padStart(2, '0')}"
        val refreshedTitle = "[Controlled tag] Refreshed favorite title"
        val refreshedAuthor = "Zulu"
        val canonicalAuthor = "Alpha"
        val refreshedCover = "https://bbs.yamibo.com/data/attachment/forum/controlled-metadata-cover.jpg"
        val knownCover = "https://bbs.yamibo.com/data/attachment/forum/known-metadata-cover.jpg"
        val canonical = "https://bbs.yamibo.com/thread-86420-1-1.html"
        val detailOnlyCover = "https://bbs.yamibo.com/data/attachment/forum/detail-metadata-cover.jpg"
        val listedArtwork = "https://bbs.yamibo.com/data/attachment/forum/listed-row-cover.jpg"
        val detailCoverTitle = "[Controlled tag] Detail artwork title"
        var detailCover: String? = listedArtwork
        var detailTitle = refreshedTitle
        var listedTitle = "Controlled favorite revision"
        var pausedModule: String? = null
        var rejectedModule: String? = null
        var entered = CompletableDeferred<Unit>()
        var release = CompletableDeferred<Unit>()
        val updates = RoomUpdateStore(database, fixtureUpdateAccess)
        val updatePolicy = UpdatePolicy(UpdateCadence.HOURS_12, unmeteredOnly = true, requiresCharging = true)
        var listedTimestamp = "1761600000"
        val wire = FixtureTransport { request ->
            requests += request
            require(request.method == NetworkMethod.GET && request.url.host == "bbs.yamibo.com")
            assertEquals("Controlled native reads must carry the seeded synthetic cookie custody",
                "fixture_session=revision-account", request.headers["cookie"])
            val parameters = query(request.url)
            require(parameters["version"] == "1")
            if (parameters["module"] == pausedModule) {
                entered.complete(Unit)
                withContext(kotlinx.coroutines.NonCancellable) { release.await() }
            }
            val response = when (parameters["module"]) {
                "profile" -> JSONObject().put("Variables", JSONObject()
                    .put("member_uid", "2468").put("member_username", "Controlled revision account"))
                "myfavthread" -> JSONObject().put("Variables", JSONObject()
                    .put("member_uid", "2468").put("member_username", "Controlled revision account")
                    .put("page", "1").put("count", mirrorIdentities.size.toString()).put("perpage", "20")
                    .put("list", JSONArray().put(JSONObject()
                        .put("id", book.remoteBookId).put("uid", "2468").put("favid", "7001")
                        .put("title", listedTitle).put("author", refreshedAuthor)
                        .put("lastpost", listedTimestamp).put("dateline", "1761500000"))
                        .put(JSONObject().put("id", unselectedBook.remoteBookId).put("uid", "2468").put("favid", "7002")
                            .put("title", "Unselected favorite stays unchanged")
                            .put("lastpost", "1761600000").put("dateline", "1761500000")).apply {
                            extraBooks.forEachIndexed { index, identity ->
                                put(JSONObject().put("id", identity.remoteBookId).put("uid", "2468")
                                    .put("favid", (7003 + index).toString()).put("title", extraTitle(index))
                                    .put("lastpost", "1761600000").put("dateline", "1761500000"))
                            }
                        }))
                "viewthread" -> {
                    require(parameters["tid"] == book.remoteBookId && parameters["authorid"] == null)
                    // Synthetic source wire metadata, parsed by the unchanged installed producer.
                    // No new physical page, chapter, reply or append-only evidence is introduced.
                    JSONObject(input.page1.toString(Charsets.UTF_8)).apply {
                        getJSONObject("Variables").apply {
                            getJSONObject("thread").put("subject", detailTitle).put("author", refreshedAuthor)
                            getJSONArray("postlist").getJSONObject(0).apply {
                                put("author", refreshedAuthor)
                                put("message", detailCover?.let {
                                    "<img src='$it' alt='Controlled cover' width='800' height='1200'>" + getString("message")
                                } ?: "<p>Controlled metadata without artwork</p>")
                            }
                            if (detailCover == null) getJSONArray("postlist").let { posts ->
                                for (index in 0 until posts.length()) posts.getJSONObject(index).apply {
                                    put("message", "<p>Controlled metadata without artwork</p>")
                                    remove("attachments")
                                }
                            }
                        }
                    }
                }
                else -> error("Unexpected native favorites request")
            }
            if (omitSecond && parameters["module"] == "myfavthread") response.getJSONObject("Variables").apply {
                getJSONArray("list").remove(1)
                put("count", (mirrorIdentities.size - 1).toString())
            }
            if (parameters["module"] == rejectedModule) response.getJSONObject("Variables").apply {
                if (rejectedModule == "myfavthread") getJSONArray("list").getJSONObject(0).put("uid", "9999")
                else getJSONObject("thread").put("tid", "99999")
            }
            HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "application/json; charset=utf-8"),
                response.toString().toByteArray(Charsets.UTF_8))
        }
        fun newFlow(): SourceFlowController {
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("Controlled favorites must not open browser verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            return flow
        }
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        val mounted = androidx.compose.runtime.mutableStateOf(false)
        val coverCache = SourceCoverCache(context)
        val media = CopyOnWriteArrayList<CoverRequest>()
        fun assertPaintedCover(color: Color) {
            val pixels = composeRule.onNodeWithTag("library-book-${book.storageKey}").assertIsDisplayed().captureToImage().toPixelMap()
            assertTrue("The signed mirror row must paint the admitted artwork", (0 until pixels.height).any { y ->
                pixels[pixels.width / 2, y] == color
            })
        }
        val repository = object : CoverRepository {
            override fun cached(request: CoverRequest): CoverUiState.Ready? = null
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                error("Mirror cover visibility cannot download offline content")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                error("Mirror cover visibility cannot read chapter media")
            override fun observe(request: CoverRequest) = kotlinx.coroutines.flow.flow {
                media += request
                val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(when (request.transportUrl) {
                        listedArtwork -> android.graphics.Color.MAGENTA
                        detailOnlyCover -> android.graphics.Color.GREEN
                        else -> android.graphics.Color.BLUE
                    })
                }
                emit(CoverUiState.Ready(bitmap))
            }
        }
        lateinit var installed: VerifiedHxpPackage
        lateinit var installer: SourceInstallController
        var flow: SourceFlowController? = null
        val models = ViewModelStore()
        val application = context.applicationContext as TsuyomiApplication
        lateinit var libraryFlow: LibraryFlowController
        lateinit var localBook: LocalBookFlow
        lateinit var publicationImports: PublicationImportCoordinator
        val navReference = AtomicReference<NavHostController>()
        val detailReference = AtomicReference<SourceDetailRouteOwner>()
        var remotePolicyBefore: org.tsuyomi.shared.librarydomain.SourceRemotePolicy? = null
        var availabilityBefore: org.tsuyomi.shared.librarydomain.SourceAvailability? = null
        try {
            main {
                installed = install(input)
                assertTrue("This regression requires the unchanged signed native-favorites producer", installed.publisherIdentity is HxpPublisherIdentity.Signed)
                assertTrue("Legacy remoteLibrary.read does not authorize flat native favorites",
                    "remote-library:read:flat" in installed.effectiveCapabilities)
                library.saveBook(org.tsuyomi.shared.librarydomain.LibraryBook(book, "Known favorite",
                    author = refreshedAuthor, authors = linkedSetOf(refreshedAuthor, canonicalAuthor),
                    canonicalUrl = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420",
                    addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME))
                library.saveBook(org.tsuyomi.shared.librarydomain.LibraryBook(unselectedBook, "Unselected favorite stays unchanged",
                    coverUrl = knownCover, canonicalUrl = "https://bbs.yamibo.com/thread-86421-1-1.html",
                    addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME))
                extraBooks.forEachIndexed { index, identity ->
                    library.saveBook(org.tsuyomi.shared.librarydomain.LibraryBook(identity, extraTitle(index),
                        coverUrl = knownCover, canonicalUrl = "https://bbs.yamibo.com/thread-${identity.remoteBookId}-1-1.html",
                        addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME))
                }
                installer = SourceInstallController(context, library)
                // Normal route bootstrap publishes the trusted package catalog used by sourceRoutes.
                // Foreground activation alone does not populate that catalog.
                installer.restoreInstalled()
                val routePackage = installer.trustedInstalledPackages.single { it.manifest.sourceId.value == book.sourceId }
                assertEquals(installed.packageSha256, routePackage.packageSha256)
                assertEquals(installed.effectiveGrantFingerprint, routePackage.effectiveGrantFingerprint)
                assertNotNull(routePackage.sourcePolicy?.favorites?.read)
                assertNotNull(installer.activateInstalledSource(book.sourceId))
                remotePolicyBefore = requireNotNull(library.sourceRemotePolicy(book.sourceId))
                availabilityBefore = requireNotNull(library.sourceAvailability(book.sourceId))
                assertTrue(requireNotNull(availabilityBefore).available)
                assertNotNull(installed.sourcePolicy?.favorites?.read)
                // Use the real persisted settings owner, without scheduling a scan or inventing evidence.
                updates.setPolicy(updatePolicy)
                updates.excludeSource(book.sourceId, true)
                assertEquals(updatePolicy, updates.snapshots.first().policy)
                assertEquals(setOf(book.sourceId), updates.snapshots.first().excludedSources)
                libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
                localBook = LocalBookFlow(application, SavedStateHandle()).also { models.put("metadata-local-book", it) }
                publicationImports = PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("metadata-imports", it) }
                // A positive account response cannot authenticate anonymous host credential authority.
                // Seed the real encrypted store, including cookie metadata required by native custody.
                org.tsuyomi.core.security.VerifiedBrowserSessionStore(context).put(
                    org.tsuyomi.core.security.SourceCredentialPartition(book.sourceId, HttpsOrigin("https://bbs.yamibo.com")),
                    org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=revision-account", "fixture-webview-agent/1",
                        cookieInfo = listOf("fixture_session=revision-account; Domain=bbs.yamibo.com; Path=/; Secure; HttpOnly")),
                )
                assertNotEquals("anonymous", SourceGatewayFactory.searchCredentialAuthority(context, installed))
                val first = newFlow().also { flow = it }
                assertTrue(first.open(installed) in setOf(SourceSessionOpenResult.OPENED, SourceSessionOpenResult.ALREADY_OPEN, SourceSessionOpenResult.PACKAGE_CHANGED))
                assertEquals("Activating/opening a source is not an explicit favorites pull", 0,
                    requests.count { query(it.url)["module"] == "myfavthread" })
                first.modern.pullFavorites()
                assertNull(first.modern.failure)
                assertTrue(first.modern.authenticated)
                assertEquals(mirrorIdentities, first.modern.favorites.map { it.identity })
                assertTrue("First listed revision establishes a baseline", first.modern.favoriteMetadataChanged.isEmpty())
                assertTrue("A read-only pull cannot COPY to local Library", library.libraryEntries().isEmpty())
                assertNull("The signed shelf row is genuinely sparse before placement", first.modern.favorites.first().coverUrl)
                assertEquals("A supplied canonical replacement is the mounted artwork referrer", canonical, first.modern.favorites.first().canonicalUrl)
                assertEquals(library.book(book)?.coverUrl, first.modern.favorites.first().coverUrl)
                assertEquals("Fresh multi-author metadata must match committed Room canonicalization", canonicalAuthor, first.modern.favorites.first().author)
                assertEquals(library.book(book)?.author, first.modern.favorites.first().author)
                assertEquals("A fresh membership pull must not crawl Detail for sparse rows", 0,
                    requests.count { query(it.url)["module"] == "viewthread" })
                val favoriteReadsBeforeCopy = requests.count { query(it.url)["module"] == "myfavthread" }
                assertEquals(1, first.modern.copyFavorites(setOf(book)))
                assertNull(first.modern.failure)
                assertEquals("COPY must not reread or mutate website favorites", favoriteReadsBeforeCopy,
                    requests.count { query(it.url)["module"] == "myfavthread" })
                assertEquals(listOf(book), library.libraryEntries().map { it.book.identity })
                library.setRating(book, 4)
                library.setReadLater(book, true)
                library.setLocalTags(book, listOf("Keep local metadata"))

                // Only the website-listed lastpost changes. The original maintained producer consumes
                // the native safeView output; no test parser or normalized metadata echo is involved.
                listedTimestamp = "1761600060"
                first.modern.pullFavorites()
                assertNull(first.modern.failure)
                assertEquals("Native public filtering must preserve the producer's listed revision evidence",
                    setOf(book), first.modern.favoriteMetadataChanged)
                first.modern.pullFavorites()
                assertNull(first.modern.failure)
                assertEquals("An unresolved mark survives an identical listed timestamp", setOf(book), first.modern.favoriteMetadataChanged)
                assertEquals(listOf(book), library.libraryEntries().map { it.book.identity })
                assertTrue(library.readerHistoryEntries().isEmpty())
                assertNull(library.progress(book))
                assertEquals(3, requests.count { query(it.url)["module"] == "myfavthread" })

                first.modern.restoreFavorites()
                assertNull(first.modern.failure)
                assertEquals(mirrorIdentities, first.modern.favorites.map { it.identity })
                assertEquals("The current owner's persisted marker survives saved restoration",
                    setOf(book), first.modern.favoriteMetadataChanged)
                assertEquals("Saved restoration must not reread website favorites", 3,
                    requests.count { query(it.url)["module"] == "myfavthread" })
                val savedRows = first.modern.favorites.toList()
                val savedObservedAt = requireNotNull(first.modern.favoritesObservedAt)
                val requestsBeforeReopen = requests.size

                first.close()
                val restored = newFlow().also { flow = it }
                assertTrue(restored.open(installed) in setOf(SourceSessionOpenResult.OPENED, SourceSessionOpenResult.ALREADY_OPEN, SourceSessionOpenResult.PACKAGE_CHANGED))
                restored.modern.restoreFavorites()
                assertNull(restored.modern.failure)
                assertEquals("Same saved display custody restores the normalized rows", savedRows, restored.modern.favorites)
                assertEquals(setOf(book), restored.modern.favoriteMetadataChanged)
                assertEquals(savedObservedAt, restored.modern.favoritesObservedAt)
                assertEquals("Passive restore must not dispatch account or membership HTTP", requestsBeforeReopen, requests.size)
                assertEquals("Retiring the website mirror owner cannot remove the local COPY",
                    listOf(book), library.libraryEntries().map { it.book.identity })

                // The explicit pull establishes a current native observation. Its unchanged
                // timestamp must preserve the already restored mark.
                restored.modern.pullFavorites()
                assertNull(restored.modern.failure)
                assertTrue(restored.modern.canCopyFavoriteShelf())
                assertEquals(mirrorIdentities, restored.modern.favorites.map { it.identity })
                assertEquals("The new complete owner must retain the persisted same-credential mark",
                    setOf(book), restored.modern.favoriteMetadataChanged)
                assertEquals(4, requests.count { query(it.url)["module"] == "myfavthread" })
                restored.modern.restoreFavorites()
                assertNull(restored.modern.failure)
                assertEquals(mirrorIdentities, restored.modern.favorites.map { it.identity })
                assertEquals("The admitted new owner's marker must restore from the persisted mirror",
                    setOf(book), restored.modern.favoriteMetadataChanged)
                assertTrue("Listed metadata changes are not signed appended-chapter updates", updates.snapshots.first().updates.isEmpty())
                assertNull(updates.previousAnchor(org.tsuyomi.shared.librarydomain.UpdateCandidate(book, book.remoteBookId, readAuthority = fixtureUpdateAuthority)))
                mounted.value = true
            }
            composeRule.setContent {
                if (mounted.value) DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    val current = requireNotNull(flow)
                    val nav = rememberNavController()
                    navReference.set(nav)
                    val owner = remember(nav) {
                        SourceRouteOwner(installer, current, coverCache, nav, {}, library, {}).also {
                            // Like the Activity, bind media after the owner subscribes to the initially empty cache.
                            current.configureCoverRepository(SourceCoverCacheState(repository, book.sourceId, installed.packageSha256, "signed-fixture"))
                        }
                    }
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val windowSize = TsuyomiWindowSize(maxWidth.value.toInt(), maxHeight.value.toInt())
                        CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                            windowSize = windowSize,
                            topBar = { route, _ ->
                                if (!destinationOwnsAppBar(route)) {
                                    TsuyomiTopBar(routeTitle(route), onNavigateUp = { nav.navigateUp() })
                                }
                            },
                            navigation = { route, entry, layout ->
                                if (destinationShowsPrimaryNavigation(route, layout)) {
                                    TsuyomiNavigation(layout = layout, items = navigationItems(),
                                        selectedRoute = entry.savedStateHandle.get<String>(BookCallerRootKey) ?: rootRouteFor(route),
                                        onSelect = { nav.selectRoot(it.route) })
                                }
                            },
                        )) {
                            NavHost(nav, startDestination = Routes.libraryMirror(book.sourceId),
                                enterTransition = { org.tsuyomi.core.ui.components.TsuyomiNavigationEnter },
                                exitTransition = { org.tsuyomi.core.ui.components.TsuyomiNavigationExit },
                                popEnterTransition = { androidx.compose.animation.EnterTransition.None },
                                popExitTransition = { androidx.compose.animation.ExitTransition.None }) {
                                sourceRoutes(navController = nav, owner = owner, libraryFlow = libraryFlow,
                                    readerPreferences = PortableReaderPreferences(), onReaderPreferencesChanged = {},
                                    detailChrome = { detail, _, _, _, _ ->
                                        detailReference.set(detail)
                                        MirrorDetailBar()
                                    },
                                    onExactChapterCompleted = { _, _, _ -> }, onRequestRemoveFromLibrary = {},
                                    localBook = localBook, publicationImports = publicationImports, sourceHomeList = { false })
                            }
                        }
                    }
                } }
            }
            composeRule.waitUntil(10_000) {
                media.any { it.transportUrl == listedArtwork } &&
                    composeRule.onAllNodesWithText(listedTitle).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("元数据有变化").assertIsDisplayed()
            composeRule.onNodeWithText("+1").assertDoesNotExist()
            composeRule.onNodeWithText(listedTitle).assertIsDisplayed()
            assertEquals("Sparse artwork reads one signed Detail before any navigation", 1,
                requests.count { query(it.url)["module"] == "viewthread" })
            assertEquals(canonical, media.single { it.transportUrl == listedArtwork }.referrerUrl)
            assertPaintedCover(Color.Magenta)
            assertEquals(4, requests.count { query(it.url)["module"] == "myfavthread" })
            composeRule.onNodeWithText("Controlled favorite revision").performTouchInput { longClick() }
            composeRule.onAllNodesWithText("刷新所选书籍").assertCountEquals(0)
            main {
                val current = requireNotNull(flow)
                assertEquals(setOf(book), current.modern.favoriteMetadataChanged)
                assertEquals(updatePolicy, updates.snapshots.first().policy)
                assertEquals(setOf(book.sourceId), updates.snapshots.first().excludedSources)
                assertTrue(updates.snapshots.first().updates.isEmpty())
                assertNull(updates.previousAnchor(org.tsuyomi.shared.librarydomain.UpdateCandidate(book, book.remoteBookId, readAuthority = fixtureUpdateAuthority)))
            }
            composeRule.onNodeWithContentDescription("退出选择").performClick()
            val mirrorEntry = composeRule.runOnIdle {
                // Resolving the sparse cover just cached Detail. Age only past the Detail
                // window, so opening the book can fetch new artwork but Back cannot pull the shelf.
                val current = requireNotNull(flow)
                val afterDetailExpiry = current.clockEpochMillis() + DETAIL_FRESHNESS_MILLIS + 1L
                current.clockEpochMillis = { afterDetailExpiry }
                requireNotNull(navReference.get().currentBackStackEntry)
            }
            detailTitle = detailCoverTitle
            detailCover = detailOnlyCover
            composeRule.onNodeWithText(listedTitle).performClick()
            composeRule.waitUntil(10_000) {
                navReference.get().currentBackStackEntry?.destination?.route == Routes.Detail &&
                    requireNotNull(flow).modern.favoriteMetadataChanged.isEmpty() &&
                    detailReference.get()?.state is org.tsuyomi.feature.book.SourceBookState.Content &&
                    (detailReference.get()?.state as? org.tsuyomi.feature.book.SourceBookState.Content)?.value?.summary?.coverUrl == detailOnlyCover &&
                    detailReference.get()?.directoryState is org.tsuyomi.feature.book.SourceBookState.Content
            }
            composeRule.onNodeWithText(detailCoverTitle).assertIsDisplayed()
            composeRule.onNodeWithText(refreshedAuthor).assertIsDisplayed()
            main {
                val entry = requireNotNull(navReference.get().currentBackStackEntry)
                assertEquals(book.sourceId, entry.savedStateHandle.get<String>(DetailSourceIdKey))
                assertEquals(installed.packageSha256, entry.savedStateHandle.get<String>(DetailPackageShaKey))
                assertEquals(book, requireNotNull(flow).selectedBook?.identity)
                assertEquals(book, (requireNotNull(detailReference.get()).state as org.tsuyomi.feature.book.SourceBookState.Content).value.summary.identity)
                assertEquals(detailOnlyCover, (requireNotNull(detailReference.get()).state as org.tsuyomi.feature.book.SourceBookState.Content).value.summary.coverUrl)
                assertTrue("The real mirror-to-Detail action acknowledges the persisted mark", requireNotNull(flow).modern.favoriteMetadataChanged.isEmpty())
            }
            // Return through the actual graph, which restores from the persisted observation again.
            val detailReads = requests.count { query(it.url)["module"] == "viewthread" }
            pressBack()
            composeRule.waitUntil(10_000) {
                navReference.get().currentBackStackEntry === mirrorEntry &&
                    requireNotNull(flow).modern.favorites.firstOrNull()?.title == detailCoverTitle &&
                    requireNotNull(flow).modern.favorites.firstOrNull()?.coverUrl == detailOnlyCover
            }
            composeRule.onNodeWithText(detailCoverTitle).assertIsDisplayed()
            composeRule.waitUntil(10_000) { media.any { it.transportUrl == detailOnlyCover } }
            assertPaintedCover(Color.Green)
            composeRule.onNodeWithText("元数据有变化").assertDoesNotExist()
            assertEquals("Returning from Detail must not pull website favorites", 4,
                requests.count { query(it.url)["module"] == "myfavthread" })
            composeRule.runOnIdle {
                assertEquals(mirrorIdentities, requireNotNull(flow).modern.favorites.map { it.identity })
            }
            assertEquals("Back must reuse the learned cover without reading Detail again", detailReads,
                requests.count { query(it.url)["module"] == "viewthread" })
            val tag = "library-book-${book.storageKey}"
            val secondTag = "library-book-${unselectedBook.storageKey}"
            val deepIndex = 12
            val deep = requireNotNull(flow).modern.favorites[deepIndex]
            val deepTag = "library-book-${deep.identity.storageKey}"
            main {
                val current = requireNotNull(flow)
                val authority = current.modern.normalizedAuthority(ActiveSourceSession(installed, current.mediaOwnerGeneration))
                val now = current.clockEpochMillis()
                withContext(Dispatchers.IO) {
                    val store = NormalizedSourceStore(context)
                    store.writeDetail(SourceBookDetail(deep, "缓存简介", emptyList(), null), authority, installed.packageSha256, now)
                    val chapter = SourceChapter("1", "缓存目录", requireNotNull(deep.canonicalUrl))
                    store.writeDirectory(SourceDirectory(deep.identity, listOf(chapter)), authority, now)
                }
            }
            val cachedRequests = requests.size
            var previousDetail = detailReference.get()
            fun verifyOpenedBook() {
                composeRule.waitUntil(10_000) {
                    navReference.get().currentDestination?.route == Routes.Detail &&
                        detailReference.get() !== previousDetail &&
                        (detailReference.get()?.state as? SourceBookState.Content)?.value?.summary?.identity == deep.identity &&
                        detailReference.get()?.directoryState is SourceBookState.Content
                }
                composeRule.onNodeWithText(deep.title).assertIsDisplayed()
                composeRule.runOnIdle { assertEquals(deep.identity, requireNotNull(flow).selectedBook?.identity) }
                previousDetail = detailReference.get()
            }
            for (list in listOf(false, true)) {
                if (list) composeRule.onNodeWithContentDescription("切换布局").performClick()
                assertBookLayout(tag, secondTag, list)
                checkMirrorReturn(composeRule, navReference.get(), tag, deepTag, deepIndex,
                    if (list) "Ylist" else "Ygrid", ::verifyOpenedBook)
                assertBookLayout(tag, secondTag, list)
                assertEquals("Cached mirror round trips must not dispatch HTTP", cachedRequests, requests.size)
            }
            composeRule.onNodeWithContentDescription("刷新列表").performClick()
            composeRule.waitUntil(10_000) {
                requests.count { query(it.url)["module"] == "myfavthread" } >= 5 && !requireNotNull(flow).modern.working
            }
            main {
                val current = requireNotNull(flow)
                assertNull(current.modern.failure)
                assertEquals("A later sparse pull must retain Detail artwork", detailOnlyCover, current.modern.favorites.first().coverUrl)
                assertEquals(canonical, current.modern.favorites.first().canonicalUrl)
                assertEquals("Fresh pulls keep committed canonical authors as well as artwork", library.book(book)?.author, current.modern.favorites.first().author)
                current.modern.restoreFavorites()
                assertNull(current.modern.failure)
                assertEquals(mirrorIdentities, current.modern.favorites.map { it.identity })
                assertTrue("Acknowledgement survives a persisted mirror restore", current.modern.favoriteMetadataChanged.isEmpty())
                assertEquals(remotePolicyBefore, library.sourceRemotePolicy(book.sourceId))
                assertEquals(availabilityBefore, library.sourceAvailability(book.sourceId))
                assertEquals(installed.packageSha256, installer.resolveInstalledSource(book.sourceId)?.packageSha256)
                assertEquals(installed.effectiveGrantFingerprint, installer.resolveInstalledSource(book.sourceId)?.effectiveGrantFingerprint)
                assertEquals(updatePolicy, updates.snapshots.first().policy)
                assertEquals(setOf(book.sourceId), updates.snapshots.first().excludedSources)
                assertTrue("No metadata operation may manufacture append-only update items", updates.snapshots.first().updates.isEmpty())
                assertNull(updates.previousAnchor(org.tsuyomi.shared.librarydomain.UpdateCandidate(book, book.remoteBookId, readAuthority = fixtureUpdateAuthority)))
                assertEquals(listOf(book), library.libraryEntries().map { it.book.identity })
                assertEquals("Only the explicit visible Refresh starts another website-favorites pull", 5,
                    requests.count { query(it.url)["module"] == "myfavthread" })
                assertTrue("Pull, restore, selected metadata refresh, Detail acknowledgement and local COPY must never write the website",
                    requests.all { it.method == NetworkMethod.GET && query(it.url)["module"] in setOf("profile", "myfavthread", "viewthread") })
                assertTrue(library.readerHistoryEntries().isEmpty())
                assertNull(library.progress(book))
            }
            composeRule.onNodeWithTag(tag).performTouchInput { longClick() }
            composeRule.onNodeWithTag(secondTag).performClick()
            composeRule.onNodeWithText("已选择 2 项").assertIsDisplayed()
            main {
                omitSecond = true
                val current = requireNotNull(flow)
                current.modern.pullFavorites()
                assertNull(current.modern.failure)
                current.modern.restoreFavorites()
                assertEquals(mirrorIdentities - unselectedBook, current.modern.favorites.map { it.identity })
            }
            composeRule.onNodeWithText("已选择 1 项").assertIsDisplayed()
            composeRule.onNodeWithTag(secondTag).assertDoesNotExist()
            composeRule.onNodeWithTag(tag).performClick()
            composeRule.onNodeWithContentDescription("退出选择").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("刷新列表").assertIsDisplayed()
            main {
                val current = requireNotNull(flow)
                assertEquals(listOf(book), library.libraryEntries().map { it.book.identity })
                val visibleBeforeRetirement = current.modern.favorites.toList()
                val storedBeforeRetirement = requireNotNull(library.book(book))
                listedTitle = "Cancelled or rejected favorite title"
                detailTitle = "Cancelled or rejected Detail title"
                detailCover = "https://bbs.yamibo.com/data/attachment/forum/retired-metadata-cover.jpg"
                for (module in listOf("myfavthread")) {
                    pausedModule = module
                    entered = CompletableDeferred(); release = CompletableDeferred()
                    coroutineScope {
                        val pending = async { current.modern.pullFavorites() }
                        withTimeout(10_000) { entered.await() }
                        pending.cancel()
                        release.complete(Unit)
                        withTimeout(10_000) { pending.join() }
                        assertTrue(pending.isCancelled)
                    }
                    pausedModule = null
                    assertEquals("Cancelled $module cannot publish late artwork", visibleBeforeRetirement, current.modern.favorites)
                    assertEquals(storedBeforeRetirement, library.book(book))
                    rejectedModule = module
                    current.modern.pullFavorites()
                    rejectedModule = null
                    assertNotNull(current.modern.failure)
                    assertEquals("Rejected $module cannot publish foreign metadata", visibleBeforeRetirement, current.modern.favorites)
                    assertEquals(storedBeforeRetirement, library.book(book))
                }
            }
        } finally {
            release.complete(Unit)
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { try { models.clear(); flow?.close() } finally { coverCache.clear() } }
        }
    }

    @Test
    fun verifiedPageCaptureDoesNotInheritPausedRequestAfterGesturelessNonredirectNavigation() {
        val requestUrl = "https://allowed.example/search?query=fixture"
        val laterPageUrl = "https://allowed.example/book/1234.htm"
        val requestMarker = "Original paused request"
        val laterPageMarker = "Distinct nonredirect page"
        val pages = mapOf(requestUrl to requestMarker, laterPageUrl to laterPageMarker).mapValues { (_, marker) ->
            """<html><body><h1 id="fixture-marker">$marker</h1></body></html>""".encodeToByteArray()
        }
        val session = ControlledWebLoginSession(
            context, "fixture.provenance", setOf(HttpsOrigin("https://allowed.example")), SourceCredentialStore(context),
        )
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        lateinit var view: WebView
        var finishedUrl: String? = null
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        suspend fun captureFixturePage(url: String, marker: String) = checkNotNull(withTimeoutOrNull(5_000) {
            // WebView 74 can finish and expose the DOM before delivering its visual commit.
            var document: JSONObject? = null
            while (document == null) {
                val generation = session.documentGeneration()
                if (generation != null && finishedUrl == url && view.url == url && view.progress == 100) {
                    val value = suspendCancellableCoroutine<String?> { continuation ->
                        view.evaluateJavascript(
                            """(function(){var marker=document.getElementById('fixture-marker');return JSON.stringify({url:window.location.href,state:document.readyState,marker:marker?marker.textContent:null});})()""",
                        ) { result -> if (continuation.isActive) continuation.resume(result) }
                    }
                    val observed = value?.let { JSONTokener(it).nextValue() as? String }?.let { JSONObject(it) }
                    if (session.documentGeneration() == generation && finishedUrl == url && view.url == url &&
                        view.progress == 100 && observed?.optString("url") == url &&
                        observed.optString("state") == "complete" && observed.optString("marker") == marker) {
                        document = observed
                    }
                }
                if (document == null) delay(16)
            }
            assertEquals("The loaded DOM, not WebView's provisional URL, must match", url, document.getString("url"))
            assertEquals("complete", document.getString("state"))
            assertEquals(marker, document.getString("marker"))
            assertEquals(url, view.url)
            session.captureCurrentPage(maxBytes = 4_096)
        }) {
            "Fixture document did not settle and capture: $url (finished=$finishedUrl, generation=${session.documentGeneration()})"
        }
        try {
            main {
                view = session.open(requestUrl, bindAsVerifiedPage = true)
                // Serve the attachment-triggered load itself, without replacing or restarting it.
                val delegate = view.webViewClient
                view.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        val page = if (request.isForMainFrame && request.method == "GET") pages[request.url.toString()] else null
                        // Never fall through to the network, including for unexpected subresources.
                        return if (page == null) {
                            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        } else {
                            WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(page))
                        }
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                        delegate.shouldOverrideUrlLoading(view, request)

                    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                        finishedUrl = null
                        delegate.onPageStarted(view, url, favicon)
                    }

                    override fun onPageCommitVisible(view: WebView, url: String) {
                        delegate.onPageCommitVisible(view, url)
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        delegate.onPageFinished(view, url)
                        finishedUrl = url
                    }

                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) =
                        delegate.onReceivedHttpError(view, request, errorResponse)

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) =
                        delegate.onReceivedError(view, request, error)

                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) =
                        delegate.onRenderProcessGone(view, detail)
                }
            }
            composeRule.setContent {
                if (mounted.value) AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
            }
            composeRule.waitForIdle()
            main {
                assertTrue(view.isAttachedToWindow)
                val original = captureFixturePage(requestUrl, requestMarker)
                assertEquals(requestUrl, original.requestUrl)
                assertEquals(requestUrl, original.pageUrl)
                assertTrue(original.html.contains(requestMarker))
                assertNotNull("The original page must have a settled production binding", session.renewalGeneration())

                val navigation = object : WebResourceRequest {
                    override fun getUrl(): Uri = Uri.parse(laterPageUrl)
                    override fun isForMainFrame(): Boolean = true
                    override fun isRedirect(): Boolean = false
                    override fun hasGesture(): Boolean = false
                    override fun getMethod(): String = "GET"
                    override fun getRequestHeaders(): Map<String, String> = emptyMap()
                }
                // Preserve the exact navigation flags; app-issued loadUrl does not call this policy callback.
                assertFalse(view.webViewClient.shouldOverrideUrlLoading(view, navigation))
                view.loadUrl(laterPageUrl)
                val later = captureFixturePage(laterPageUrl, laterPageMarker)
                assertEquals(laterPageUrl, later.pageUrl)
                assertTrue(later.html.contains(laterPageMarker))
                assertFalse(later.html.contains(requestMarker))
                assertNotEquals(requestUrl, later.requestUrl)
                assertEquals(laterPageUrl, later.requestUrl)
                assertNull(session.renewalGeneration())
            }
        } finally {
            try {
                composeRule.runOnIdle { mounted.value = false }
                composeRule.waitForIdle()
            } finally {
                main { session.cancel() }
            }
        }
    }

    private suspend fun resumeHomeRenewal(flow: SourceFlowController, installed: VerifiedHxpPackage,
        input: Provider, requests: List<HostHttpRequest>, ownerId: String) {
        val capability = requireNotNull(flow.modern.readVerification("home", ownerId))
        val retry = requireNotNull(flow.modern.renewalReadRetry(capability, ownerId))
        val request = requests.last()
        val url = request.url.toString()
        val page = org.tsuyomi.core.webview.CapturedVerifiedPage(url, url, homeWire(input, request).toString())
        assertTrue("Original signed native classifier must approve the exact paused request", flow.classifyNativeReadVerification(installed, capability, page))
        flow.modern.retire()
        assertTrue(flow.reopenWithStoredCredentials())
        retry()
    }

    private fun homeWire(input: Provider, request: HostHttpRequest,
        extraTypes: Map<String, String> = emptyMap(), emptyBoards: Set<String> = emptySet(), repeatHomeItems: Boolean = false): JSONObject {
        require(request.method == NetworkMethod.GET && request.url.host == "bbs.yamibo.com")
        val parameters = query(request.url)
        require(parameters["module"] == "forumdisplay" && (parameters["page"] in listOf("1", "2") ||
            parameters["page"] == "3" && parameters["typeid"] != null))
        val board = parameters.getValue("fid")
        val type = mapOf("49" to "119", "55" to "120", "60" to "121").getValue(board)
        // The response owns available options; unknown saved choices must reach the producer's validation.
        val fixture = JSONObject(requireNotNull(input.home).toString(Charsets.UTF_8)).getJSONObject("board49")
        val variables = fixture.getJSONObject("Variables")
        // Host-authored board/type/page wire fixtures, parsed by the unchanged external producer.
        variables.put("page", parameters.getValue("page"))
        variables.getJSONObject("threadtypes").put("types", JSONObject().put(type, "Controlled type $type").apply {
            extraTypes.forEach { (value, label) -> put(value, label) }
        })
        variables.getJSONObject("forum").put("fid", board).put("name", "Controlled board $board")
        if (parameters["typeid"] != null) {
            // The board total only bounds traversal: filtered pages need a full page before that bound.
            variables.getJSONObject("forum").put("threads", (variables.getString("tpp").toInt() * 3).toString())
        }
        if (board in emptyBoards) {
            require(parameters["typeid"] == null && parameters["page"] == "1")
            variables.getJSONObject("forum").put("threads", "0")
            variables.put("forum_threadlist", JSONArray())
        }
        val threads = variables.getJSONArray("forum_threadlist")
        if (parameters["page"] == "2") {
            if (parameters["typeid"] == null) threads.remove(1)
            if (!repeatHomeItems) for (index in 0 until threads.length()) threads.getJSONObject(index).put("tid", (86422 + index).toString())
        } else if (parameters["page"] == "3") {
            for (index in 0 until threads.length()) threads.getJSONObject(index).put("tid", (86500 + index).toString())
        }
        val responseType = parameters["typeid"]?.takeIf { it == type || it in extraTypes } ?: type
        for (index in 0 until threads.length()) threads.getJSONObject(index).put("fid", board).put("typeid", responseType)
        return fixture
    }

    private fun homeFlow(input: Provider, requests: MutableList<HostHttpRequest>,
        extraTypes: Map<String, String> = emptyMap(), emptyBoards: Set<String> = emptySet(),
        verificationRequests: Set<Int> = emptySet(), loginRequiredRequests: Set<Int> = emptySet(), repeatHomeItems: Boolean = false,
        switchOverlay: String? = null, beforeResponse: suspend () -> Unit): SourceFlowController {
        val transport = FixtureTransport { request ->
            requests += request
            beforeResponse()
            val fixture = homeWire(input, request, extraTypes, emptyBoards, repeatHomeItems)
            if (requests.size in loginRequiredRequests) {
                // Known Discuz guest denial for the selected light-novel board; the signed producer owns classification.
                fixture.put("Message", JSONObject().put("messageval", "custom//1").put("messagestr", "Example:查无此区"))
                    .put("Variables", JSONObject())
            } else if (requests.size in verificationRequests) fixture.put("Message", JSONObject()
                .put("messageval", "verification-required").put("messagestr", "Controlled native verification"))
            HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "application/json; charset=utf-8"),
                fixture.toString().toByteArray(Charsets.UTF_8))
        }
        return homeController(transport, switchOverlay)
    }

    private fun homeController(transport: FixtureTransport, switchOverlay: String? = null): SourceFlowController {
        lateinit var flow: SourceFlowController
        flow = controller { pkg ->
            if (pkg.manifest.sourceId.value == switchOverlay) return@controller FakeSession()
            val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, transport, directActionTokens),
                nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
            ExtensionSourceFlowSession(client, { throw AssertionError("Home restoration must not use browser verification") },
                SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
        }
        return flow
    }

    @Test
    fun nativeForumLogicalReadRejectsAbaBetweenPagesAndAtSuspendedCatalogueCommit() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val wire = transport(input, requests) {}
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val sdk = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
                ExtensionSourceFlowSession(sdk, { throw AssertionError("Unexpected browser handoff") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val book = BookIdentity.Remote(installed.manifest.sourceId.value, "86420")
            val summary = SourceBookSummary(book, "Controlled epoch thread", author = null, coverUrl = null,
                canonicalUrl = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            var source: InstalledForumReaderSource? = null
            var reader: ForumReaderController? = null
            var release = CompletableDeferred<Unit>()
            try {
                flow.open(installed); flow.prepareBook(summary)
                val captured = flow.captureForumSource(installed, book).also { source = it }
                val operation = captured.captureOperation()
                val initial = captured.load(ForumPageTarget.PhysicalPage(1), false, captured.limits.deadlineMillis, operation)
                val lease = captured.lease(initial)
                val durable = flow.forumStore(captured,
                    SourceCoverCacheState(null, book.sourceId, installed.packageSha256, captured.credentialPartition), summary.canonicalUrl)
                var suspendAt: String? = null
                var entered = CompletableDeferred<Unit>()
                val store = object : ForumReaderStore by durable {
                    override suspend fun writePage(lease: ForumSourceLease, page: ForumPageResult, fence: ForumCacheWriteFence) {
                        if (suspendAt == "page") { suspendAt = null; entered.complete(Unit); release.await() }
                        durable.writePage(lease, page, fence)
                    }
                    override suspend fun writeCatalogue(lease: ForumSourceLease, catalogue: VerifiedForumCatalogue, fence: ForumCacheWriteFence) {
                        if (suspendAt == "catalogue") { suspendAt = null; entered.complete(Unit); release.await() }
                        durable.writeCatalogue(lease, catalogue, fence)
                    }
                }
                val engine = ForumReaderController(lease, captured, store, {}).also { reader = it }
                engine.loadInitial(initial, operation)
                assertNull(engine.state.failure)
                for (phase in listOf("page", "catalogue")) {
                    val before = durable.readCatalogue(lease)
                    val requestCount = requests.size
                    suspendAt = phase; entered = CompletableDeferred(); release = CompletableDeferred()
                    coroutineScope {
                        val pending = async { runCatching { engine.buildCatalogue() } }
                        withTimeout(30_000) { entered.await() }
                        library.setSourceEnabled(book.sourceId, false)
                        flow.sourceOptionsChanged(book.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                        library.setSourceEnabled(book.sourceId, true)
                        flow.sourceOptionsChanged(book.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                        release.complete(Unit)
                        assertTrue(withTimeout(30_000) { pending.await() }.exceptionOrNull() is CancellationException)
                    }
                    assertEquals("Retired logical operation cannot replace durable catalogue evidence", before, durable.readCatalogue(lease))
                    assertEquals(before?.fingerprint, engine.state.acceptedCatalogue?.fingerprint)
                    if (phase == "page") assertEquals("No later page may renew the retired epoch", requestCount + 1, requests.size)
                    engine.buildCatalogue()
                    assertTrue("A new explicit operation after re-enable uses fresh authority", engine.state.catalogue is ForumCatalogueState.Complete)
                }
                val retained = requireNotNull(durable.readCatalogue(lease))
                val beforeDisabled = requests.size
                library.setSourceEnabled(book.sourceId, false)
                flow.sourceOptionsChanged(book.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                val offline = ForumReaderController(lease, captured, durable, {})
                try {
                    offline.loadPhysical(offlineOnly = true); offline.restoreCatalogue()
                    assertNull(offline.state.failure)
                    assertEquals(retained, offline.state.acceptedCatalogue)
                    assertEquals(beforeDisabled, requests.size)
                } finally { offline.close() }
            } finally { release.complete(Unit); reader?.close(); source?.close(); flow.close() }
        }
    }

    @Test
    fun sourceRetirementAndPrecommitFenceRejectProviderPagesWithoutWritingPrivateRecords() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var hold = false
            val wire = transport(input, requests) {
                if (hold) { entered.complete(Unit); release.await() }
            }
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("Unexpected browser handoff") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
            val summary = SourceBookSummary(book, "Controlled thread", author = null, coverUrl = null,
                canonicalUrl = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            try {
                flow.open(installed)
                flow.prepareBook(summary)
                val source = flow.captureForumSource(installed, book)
                val initial = source.load(ForumPageTarget.PhysicalPage(1), false, 10_000, source.captureOperation())
                val lease = source.lease(initial)
                val store = flow.forumStore(source, SourceCoverCacheState(null, book.sourceId, installed.packageSha256, source.credentialPartition), summary.canonicalUrl)
                val rejected = ForumCacheWriteFence(lease, 1, 1, networkAdmission = {}, commit = { it() }) { false }
                try { store.writePage(lease, initial, rejected); fail("A retired atomic precommit fence wrote a page") }
                catch (_: CancellationException) { }
                assertNull(store.readPage(lease, 1))
                hold = true
                coroutineScope {
                    val pending = async { source.load(ForumPageTarget.Post("9004"), false, 10_000, source.captureOperation()) }
                    withTimeout(10_000) { entered.await() }
                    flow.prepareBook(summary.copy(identity = BookIdentity.Remote(book.sourceId, "86421")))
                    release.complete(Unit)
                    try { pending.await(); fail("A retired installed source published a physical response") }
                    catch (_: CancellationException) { }
                }
                assertFalse(source.isCurrent(lease))
                assertEquals(2, requests.size) // initial physical + resolver only; retirement prevents the second PID GET.
                assertTrue(library.readerHistoryEntries().isEmpty())
                assertNull(library.progress(book))
                source.close()
            } finally { release.complete(Unit); flow.close() }
        }
    }

    @Test
    fun nativeRealProviderPostReadUsesObserved301LocationWithEmptyBody() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val physical = transport(input, requests) {}
            val location = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420&page=2&pid=9004#pid9004"
            val wire = FixtureTransport { request ->
                if (query(request.url)["goto"] == "findpost") {
                    requests += request
                    assertEquals(NetworkMethod.GET, request.method)
                    assertEquals("https://bbs.yamibo.com/forum.php?mod=redirect&goto=findpost&ptid=86420&pid=9004", request.url.toString())
                    // No followed URL or body can substitute for the optional fourth parser argument.
                    HostHttpResponse(301, request.url, HostResponseHeaders.of("Location" to location), ByteArray(0))
                } else physical.execute(request)
            }
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("Unexpected browser handoff") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val book = BookIdentity.Remote(installed.manifest.sourceId.value, "86420")
            val summary = SourceBookSummary(book, "Observed redirect thread", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            var captured: InstalledForumReaderSource? = null
            try {
                flow.open(installed)
                flow.prepareBook(summary)
                val source = flow.captureForumSource(installed, book).also { captured = it }
                val page = source.load(ForumPageTarget.Post("9004"), false, source.limits.deadlineMillis, source.captureOperation())
                assertEquals(book, page.book)
                assertEquals("86420", page.threadId)
                assertEquals(2, page.physicalPage)
                assertEquals("2468", page.ownerId)
                assertEquals(book, page.document.identity.book)
                assertEquals("thread-86420-page-2", page.document.identity.contentId)
                assertEquals(ReaderDocumentKind.THREAD_PAGE, page.document.kind)
                assertEquals(book, page.navigation.book)
                assertEquals("86420", page.navigation.threadId)
                assertEquals(page.document.identity.contentId, requireNotNull(page.navigation.canonical(2)).contentId)
                val posts = page.document.blocks.filterIsInstance<ReaderBlock.Post>()
                assertEquals(listOf("9004", "9005", "9006"), posts.map { it.postId })
                val target = posts.single { it.postId == "9004" }
                assertEquals("post-9004", target.blockId)
                assertEquals("2468", target.authorId)
                assertEquals(listOf("Second-page beginning.", "Second-page ending."),
                    target.blocks.filterIsInstance<ReaderBlock.Paragraph>().map { it.text })
                assertEquals(target.blockId, page.document.anchors.getValue("pid9004").blockId)
                assertEquals("Only findpost and the admitted physical-page GET are legal", 2, requests.size)
                val followup = requests[1]
                assertEquals(NetworkMethod.GET, followup.method)
                assertEquals("bbs.yamibo.com", followup.url.host)
                assertEquals("/api/mobile/index.php", followup.url.path)
                assertEquals("viewthread", query(followup.url)["module"])
                assertEquals("86420", query(followup.url)["tid"])
                assertEquals("2", query(followup.url)["page"])
                assertNull(query(followup.url)["pid"])
                assertTrue("The observed Location is evidence, never an implicit transport hop", requests.none { it.url.toString() == location })
                assertNull(library.progress(book))
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally { captured?.close(); flow.close() }
        }
    }

    @Test
    fun nativeRealProviderPostReadRejectsObservedLocationConflictingWithActiveBody() = runBlocking {
        val input = externalProvider()
        withContext(Dispatchers.Main.immediate) {
            val installed = install(input)
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            val physical = transport(input, requests) {}
            val location = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420&page=2&pid=9004#pid9004"
            val conflicting = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420&page=1&pid=9004#pid9004"
            var body = ""
            val wire = FixtureTransport { request ->
                if (query(request.url)["goto"] == "findpost") {
                    requests += request
                    assertEquals(NetworkMethod.GET, request.method)
                    assertEquals("https://bbs.yamibo.com/forum.php?mod=redirect&goto=findpost&ptid=86420&pid=9004", request.url.toString())
                    HostHttpResponse(301, request.url,
                        HostResponseHeaders.of("Location" to location, "Content-Type" to "text/html; charset=utf-8"), body.toByteArray(Charsets.UTF_8))
                } else physical.execute(request)
            }
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("Unexpected browser handoff") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val book = BookIdentity.Remote(installed.manifest.sourceId.value, "86420")
            val summary = SourceBookSummary(book, "Conflicting redirect thread", null, null,
                "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
            var captured: InstalledForumReaderSource? = null
            try {
                flow.open(installed)
                flow.prepareBook(summary)
                val source = flow.captureForumSource(installed, book).also { captured = it }
                for (activeBody in listOf(
                    "<html><head><meta http-equiv='refresh' content='0;url=$conflicting'></head><body></body></html>",
                    "<html><head><script>window.location.href = '$conflicting';</script></head><body></body></html>",
                )) {
                    body = activeBody
                    requests.clear()
                    var accepted: ForumPageResult? = null
                    try {
                        accepted = source.load(ForumPageTarget.Post("9004"), false, source.limits.deadlineMillis, source.captureOperation())
                        fail("Conflicting observed physical pages must not publish a post response")
                    } catch (failure: ForumEvidenceException) {
                        assertEquals(ForumEvidenceFailureKind.STRUCTURAL, failure.kind)
                    }
                    assertNull(accepted)
                    assertEquals("Reject all contradictory destinations before any physical follow-up", 1, requests.size)
                    assertEquals("findpost", query(requests.single().url)["goto"])
                    assertNull(library.progress(book))
                    assertTrue(library.readerHistoryEntries().isEmpty())
                }
            } finally { captured?.close(); flow.close() }
        }
    }

    private data class Provider(
        val archive: ByteArray,
        val archiveSha256: String,
        val module: ByteArray,
        val policy: ByteArray,
        val page1: ByteArray,
        val page2: ByteArray,
        val home: ByteArray?,
    )

    private fun externalProvider(needHome: Boolean = false): Provider {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("External provider opt-in requires forumProviderArchive/Module/Policy/Page1/Page2 files and their Sha256 arguments",
            args.keySet().any { it.startsWith("forumProvider") })
        fun bytes(name: String): ByteArray {
            val path = requireNotNull(args.getString(name)) { "Missing external artifact $name" }
            val expected = requireNotNull(args.getString("${name}Sha256")) { "Missing recorded provenance digest for $name" }
            require(expected.matches(Regex("[a-f0-9]{64}")))
            val file = File(path)
            require(file.isFile && file.length() in 1..2_097_152) { "Unreadable or oversized external artifact $name" }
            return file.readBytes().also { require(sha256(it) == expected) { "External artifact digest mismatch: $name" } }
        }
        val archive = bytes("forumProviderArchive")
        val archiveSha256 = requireNotNull(args.getString("forumProviderArchiveSha256"))
        val module = bytes("forumProviderModule")
        val policy = bytes("forumProviderPolicy")
        val first = JSONObject(bytes("forumProviderPage1").toString(Charsets.UTF_8))
        // Host-authored synthetic directory evidence exercises two real candidate starts. Never replace provider exports.
        val intro = first.getJSONObject("Variables").getJSONArray("postlist").getJSONObject(0)
        intro.put("message", "<a href='forum.php?mod=viewthread&amp;tid=86420&amp;page=1&amp;pid=9001#pid9001'>First chapter</a>" + intro.getString("message"))
        return Provider(archive, archiveSha256, module, policy, first.toString().toByteArray(), bytes("forumProviderPage2"),
            if (needHome) bytes("forumProviderHome") else null)
    }

    private suspend fun install(input: Provider): VerifiedHxpPackage {
        val archive = File(context.cacheDir, "external-forum-provider-test.hxp")
        try {
            // Import the frozen producer archive unchanged; never reconstruct its manifest or grants.
            archive.writeBytes(input.archive)
            val installer = SourceInstallController(context, library)
            installer.prepare(Uri.fromFile(archive), context.contentResolver)
            val publisherRequired = installer.state as? org.tsuyomi.feature.browse.BrowseUiState.PublisherKeyRequired
            var expectedPublisherFingerprint: String? = null
            if (publisherRequired != null) {
                val args = InstrumentationRegistry.getArguments()
                assertEquals("Signed fixture must request its recorded publisher identity",
                    requireNotNull(args.getString("sourcePolicyPublisherKeyId")), publisherRequired.keyId)
                val publicKey = requireNotNull(args.getString("sourcePolicyPublisherPublicKeyBase64"))
                installer.providePublisherKey(publicKey)
                expectedPublisherFingerprint = sha256(java.util.Base64.getDecoder().decode(publicKey))
            }
            val approval = installer.state as? org.tsuyomi.feature.browse.BrowseUiState.Approval
            check(approval != null) { installer.state.toString() }
            assertEquals("Prepared archive differs from the frozen producer input", input.archiveSha256, approval.packageSha256)
            if (expectedPublisherFingerprint != null) {
                assertEquals(expectedPublisherFingerprint, approval.publisherFingerprint)
                assertTrue("User-added signed publisher requires explicit non-official execution consent", approval.requiresNonOfficialConsent)
                assertNull("Supplying a publisher key cannot activate the archive before approval", installer.activePackage)
            }
            installer.approve(allowUnsignedRisk = approval.publisherFingerprint == null, allowDowngrade = false,
                allowNonOfficial = approval.requiresNonOfficialConsent, expectedPackageSha256 = input.archiveSha256)
            check(installer.state is org.tsuyomi.feature.browse.BrowseUiState.Installed) { installer.state.toString() }
            val verified = requireNotNull(installer.activePackage)
            assertEquals("Installed archive differs from the frozen producer input", input.archiveSha256, verified.packageSha256)
            assertEquals(approval.publisherFingerprint, verified.publisherFingerprint)
            if (publisherRequired != null) {
                assertEquals(publisherRequired.keyId, verified.manifest.publisherKeyId)
                assertEquals(PublisherTrust.USER_ADDED, verified.publisherTrust)
                assertTrue((context.applicationContext as TsuyomiApplication).packageTrust.isApproved(verified))
            }
            assertArrayEquals("Verified producer module differs from the original input", input.module, verified.readVerifiedEntryModule())
            val policy = ZipInputStream(ByteArrayInputStream(verified.archiveBytes)).use { zip ->
                var value: ByteArray? = null
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == SourcePolicyV1.ASSET_PATH) {
                        value = zip.readBytes()
                        break
                    }
                }
                requireNotNull(value) { "Verified producer archive is missing ${SourcePolicyV1.ASSET_PATH}" }
            }
            assertArrayEquals("Verified producer policy differs from the original input", input.policy, policy)
            return verified
        } finally { archive.delete() }
    }

    private class FixtureTransport(private val respond: suspend (HostHttpRequest) -> HostHttpResponse) :
        HostHttpTransport, HostNativeSingleHandoffTransport {
        override suspend fun execute(request: HostHttpRequest): HostHttpResponse = respond(request)
        override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
            requireNotNull(request.nativeAcceptance).invoke()
            return respond(request)
        }
    }

    private fun transport(input: Provider, requests: MutableList<HostHttpRequest>, admission: suspend () -> Unit) = FixtureTransport { request ->
        requests += request
        admission()
        require(request.method == NetworkMethod.GET && request.url.host == "bbs.yamibo.com")
        val query = query(request.url)
        val resolver = query["goto"] == "findpost"
        val bytes = if (resolver) {
            val pid = requireNotNull(query["pid"])
            val page = when (pid) { "9001" -> 1; "9004", "9006" -> 2; else -> error("Unexpected PID $pid") }
            val target = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420&page=$page&pid=$pid#pid$pid"
            "<html><head><meta http-equiv='refresh' content='0;url=$target'></head><body>Controlled redirect evidence</body></html>".toByteArray()
        } else if (query["authorid"] != null) {
            require(query["authorid"] == "2468" && query["page"] == "1")
            val boundary = JSONObject(input.page1.toString(Charsets.UTF_8))
            val variables = boundary.getJSONObject("Variables")
            val ownerPosts = JSONArray()
            listOf(input.page1, input.page2).forEach { pageBytes ->
                val posts = JSONObject(pageBytes.toString(Charsets.UTF_8)).getJSONObject("Variables").getJSONArray("postlist")
                for (index in 0 until posts.length()) {
                    val post = posts.getJSONObject(index)
                    if (post.getString("authorid") == query["authorid"]) ownerPosts.put(post)
                }
            }
            // Controlled owner-filtered metadata is distinct from physical thread pagination.
            variables.put("postlist", ownerPosts).put("page", "1").put("totalpage", "1").put("ppp", "20")
            boundary.toString().toByteArray(Charsets.UTF_8)
        } else when (query["page"]) { "1" -> input.page1; "2" -> input.page2; else -> error("Unexpected physical target ${request.url}") }
        HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to if (resolver) "text/html; charset=utf-8" else "application/json; charset=utf-8"), bytes)
    }
    private fun query(uri: URI): Map<String, String> = uri.rawQuery.orEmpty().split('&').associate { part ->
        part.substringBefore('=') to part.substringAfter('=')
    }
    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
