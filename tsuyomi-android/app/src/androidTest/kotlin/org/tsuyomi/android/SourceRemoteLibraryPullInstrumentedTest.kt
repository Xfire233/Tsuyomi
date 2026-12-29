/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.graphics.Bitmap
import android.net.Uri
import android.widget.FrameLayout
import androidx.room.Room
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.createGraph
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostNativeSingleHandoffTransport
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.HostPublicResourceTransport
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.database.TsuyomiDatabase
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.layout.TsuyomiWindowSize
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.core.webview.ControlledWebLoginSession
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.MediaPurpose
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.PublisherTrust
import org.tsuyomi.source.extensionmanager.SourceFailureCodeV1
import org.tsuyomi.source.extensionmanager.SourceProjectionException
import org.tsuyomi.source.extensionmanager.SourceExtensionClient

@RunWith(AndroidJUnit4::class)
internal class SourceRemoteLibraryPullInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun libraryFavoriteFolderLoadsVisibleArtworkThenRefreshesOnlyTheOpenedOrSelectedBook() {
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        val application = context.applicationContext as TsuyomiApplication
        val sourceId = SOURCE_FLOW_TEST_SOURCE_ID
        val targetId = "folder-visible-book"
        // The Room mirror orders by title, not by transport page position.
        val listed = summary(sourceId, "55001", "00 网站收藏原书名").copy(remoteTargetId = targetId)
        val refreshedTitle = "00 网站收藏新书名"
        val other = summary(sourceId, "55002", "其他分组").copy(remoteTargetId = "other-folder")
        val oldArtwork = "https://www.wenku8.net/fixture-old-cover.png"
        val newArtwork = "https://www.wenku8.net/fixture-new-cover.png"
        val farBook = summary(sourceId, "55999", "视口外书籍").copy(remoteTargetId = targetId)
        val listedBooks = listOf(listed) + List(30) { index ->
            summary(sourceId, "551${index.toString().padStart(2, '0')}", "分组书籍 $index")
                .copy(remoteTargetId = targetId, coverUrl = oldArtwork, coverPurpose = MediaPurpose.PUBLIC)
        } + listOf(farBook, other)
        val deepIndex = 18
        val deep = listedBooks.filter { it.remoteTargetId == targetId }.sortedBy { it.title }[deepIndex]
        val initialChapter = org.tsuyomi.shared.sourcecontract.SourceChapter("1", "缓存目录", "https://www.wenku8.net/fixture-1.htm")
        val latestChapter = initialChapter.copy(chapterId = "2", title = "新目录", url = "https://www.wenku8.net/fixture-2.htm")
        val detailReads = CopyOnWriteArrayList<String>()
        val directoryReads = CopyOnWriteArrayList<String>()
        val media = CopyOnWriteArrayList<org.tsuyomi.core.media.api.CoverRequest>()
        val pulls = java.util.concurrent.atomic.AtomicInteger()
        val offline = AtomicBoolean(false)
        val enteredRefresh = CompletableDeferred<Unit>()
        val finishRefresh = CompletableDeferred<Unit>()
        val coverCache = SourceCoverCache(context)
        val models = ViewModelStore()
        val navReference = AtomicReference<NavHostController>()
        val detailReference = AtomicReference<SourceDetailRouteOwner>()
        lateinit var libraryFlow: LibraryFlowController
        lateinit var localBook: LocalBookFlow
        lateinit var imports: PublicationImportCoordinator
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val currentBooks = AtomicReference(listedBooks)
        val folderExists = AtomicBoolean(true)
        val flow = controller { FakeSession(
            listRemote = { pulls.incrementAndGet(); RemoteLibraryPage(currentBooks.get(), null, true) },
            targetsResult = { org.tsuyomi.shared.sourcecontract.RemoteLibraryTargetsResult(sourceId, listOfNotNull(
                org.tsuyomi.shared.sourcecontract.RemoteTarget(targetId, "可见分组").takeIf { folderExists.get() },
                org.tsuyomi.shared.sourcecontract.RemoteTarget("other-folder", "其他分组"),
            )) },
            detail = { book ->
                detailReads += book.identity.remoteBookId
                if (offline.get()) throw SourceException(SourceErrorCode.NETWORK_OFFLINE,
                    org.tsuyomi.shared.sourcecontract.SourceDiagnostic("offline-favorite", "detail", "offline"))
                val first = detailReads.size == 1
                if (!first) { enteredRefresh.complete(Unit); finishRefresh.await() }
                val summary = if (book.identity == deep.identity) deep else listed.copy(title = if (first) listed.title else refreshedTitle,
                    coverUrl = if (first) oldArtwork else newArtwork, coverPurpose = MediaPurpose.PUBLIC)
                org.tsuyomi.shared.sourcecontract.SourceBookDetail(summary, "书籍简介", emptyList(), null)
            },
            directoryResult = { id ->
                directoryReads += id
                if (offline.get()) throw SourceException(SourceErrorCode.NETWORK_OFFLINE,
                    org.tsuyomi.shared.sourcecontract.SourceDiagnostic("offline-favorite", "directory", "offline"))
                org.tsuyomi.shared.sourcecontract.SourceDirectory(if (id == deep.identity.remoteBookId) deep.identity else listed.identity,
                    listOf(initialChapter, latestChapter))
            },
        ) }
        fun assertPaintedCover(color: Color) {
            val row = composeRule.onNodeWithTag("library-book-${listed.identity.storageKey}").assertIsDisplayed()
            val pixels = row.captureToImage().toPixelMap()
            // A retiring touch highlight may tint the cover, but must not hide or replace it.
            assertTrue("The visible row must paint its actual artwork: $color", (0 until pixels.height).any { y ->
                val pixel = pixels[pixels.width / 2, y]
                kotlin.math.abs(pixel.red - color.red) < 0.1f && kotlin.math.abs(pixel.green - color.green) < 0.1f &&
                    kotlin.math.abs(pixel.blue - color.blue) < 0.1f
            })
        }
        val repository = object : org.tsuyomi.core.media.api.CoverRepository {
            override fun cached(request: org.tsuyomi.core.media.api.CoverRequest): org.tsuyomi.core.media.api.CoverUiState.Ready? = null
            override suspend fun cacheForOffline(request: org.tsuyomi.core.media.api.CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                error("Visible artwork must not enter chapter download")
            override suspend fun readOffline(request: org.tsuyomi.core.media.api.CoverRequest, admission: () -> Unit) =
                error("Visible artwork must use the existing cover repository")
            override fun observe(request: org.tsuyomi.core.media.api.CoverRequest) = kotlinx.coroutines.flow.flow {
                media += request
                val artwork = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(if (request.transportUrl == oldArtwork) android.graphics.Color.MAGENTA else android.graphics.Color.GREEN)
                }
                emit(org.tsuyomi.core.media.api.CoverUiState.Ready(artwork))
            }
        }
        lateinit var installed: org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
        try {
            main {
                installed = installFixture()
                fixtureInstaller.restoreInstalled()
                putCredential(sourceId)
                flow.open(installed)
                assertTrue(flow.refreshRemoteLibrarySnapshot(installed) is RemoteLibrarySnapshotRefreshResult.Success)
                val folder = requireNotNull(flow.remoteMirrorSnapshot(installed)).books.filter { it.targetId == targetId }
                assertEquals(listed.identity, folder.first().book.identity)
                assertEquals(farBook.identity, folder.last().book.identity)
                val authority = SourceGatewayFactory.durableOwner(context, installed)
                withContext(Dispatchers.IO) { NormalizedSourceStore(context).writeDirectory(
                    org.tsuyomi.shared.sourcecontract.SourceDirectory(listed.identity, listOf(initialChapter)), authority, fetchedAtEpochMillis = 0L) }
                libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
                libraryFlow.setWebsiteGroupingEnabled(sourceId, true, "fixture grouping failed")
                localBook = LocalBookFlow(application, SavedStateHandle()).also { models.put("folder-local", it) }
                imports = PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("folder-import", it) }
            }
            composeRule.setContent {
                if (mounted.value) DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    val nav = rememberNavController()
                    navReference.set(nav)
                    val owner = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, coverCache, nav, {}, library, {}).also {
                        flow.configureCoverRepository(SourceCoverCacheState(repository, sourceId, installed.packageSha256, "fixture"))
                    } }
                    CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                        TsuyomiWindowSize(400, 800), topBar = { _, _ -> }, navigation = { _, _, _ -> },
                    )) {
                        NavHost(nav, startDestination = Routes.libraryMirrorFolder(sourceId, targetId),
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
                                localBook = localBook, publicationImports = imports, sourceHomeList = { false })
                        }
                    }
                } }
            }
            val initialArtwork = listed.copy(coverUrl = oldArtwork, coverPurpose = MediaPurpose.PUBLIC)
            composeRule.waitUntil(conditionDescription = "The placed sparse favorite displays its resolved artwork", timeoutMillis = 10_000) {
                flow.coverState(initialArtwork) is org.tsuyomi.core.media.api.CoverUiState.Ready
            }
            composeRule.onNodeWithText(listed.title).assertIsDisplayed()
            composeRule.onNodeWithTag("library-book-${farBook.identity.storageKey}").assertDoesNotExist()
            assertPaintedCover(Color.Magenta)
            assertEquals(listOf(listed.identity.remoteBookId), detailReads)
            assertTrue(directoryReads.isEmpty())
            val firstArt = media.first { (it.sourceReference as? org.tsuyomi.core.media.api.SourceMediaReference.Cover)?.remoteBookId == listed.identity.remoteBookId }
            assertEquals(listed.canonicalUrl, firstArt.referrerUrl)
            assertEquals(MediaPurpose.PUBLIC, firstArt.purpose)
            main {
                val authority = SourceGatewayFactory.durableOwner(context, installed)
                withContext(Dispatchers.IO) {
                    NormalizedSourceStore(context).writeDetail(
                        org.tsuyomi.shared.sourcecontract.SourceBookDetail(initialArtwork, "书籍简介", emptyList(), null),
                        authority,
                        packageRevision = installed.packageSha256,
                        fetchedAtEpochMillis = 0L,
                    )
                }
            }
            composeRule.onNodeWithText(listed.title).performClick()
            composeRule.waitUntil(10_000) { enteredRefresh.isCompleted }
            composeRule.onNodeWithText(listed.title).assertIsDisplayed()
            main {
                assertEquals(Routes.Detail, navReference.get().currentDestination?.route)
                val current = requireNotNull(detailReference.get())
                assertEquals(initialChapter, (current.directoryState as SourceBookState.Content).value.chapters.single())
                withTimeout(3_000) { current.execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name) }
                assertEquals(2, detailReads.size)
            }
            finishRefresh.complete(Unit)
            composeRule.waitUntil(10_000) {
                (detailReference.get()?.directoryState as? SourceBookState.Content)?.value?.chapters?.size == 2
            }
            composeRule.waitUntil(10_000) { media.any { it.transportUrl == newArtwork } }
            pressBack()
            composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText(refreshedTitle).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithText(refreshedTitle).assertIsDisplayed()
            main {
                assertEquals(Routes.LibraryMirrorFolder, navReference.get().currentDestination?.route)
                assertEquals(listed.canonicalUrl, media.first { it.transportUrl == newArtwork }.referrerUrl)
            }
            assertPaintedCover(Color.Green)
            val bookTag = "library-book-${listed.identity.storageKey}"
            var previousDetail = detailReference.get()
            fun verifyDetail() {
                composeRule.waitUntil(10_000) { detailReference.get() !== previousDetail }
                awaitOpenedBook(navReference.get(), detailReference, deep.identity, deep.title, anchoredDirectory = true)
                previousDetail = detailReference.get()
                composeRule.runOnIdle {
                    assertEquals(listOf(initialChapter, latestChapter),
                        (detailReference.get().directoryState as SourceBookState.Content).value.chapters)
                }
            }
            checkMirrorReturn(composeRule, navReference.get(), bookTag, "library-book-${deep.identity.storageKey}",
                deepIndex, "W", ::verifyDetail)
            assertPaintedCover(Color.Green)
            composeRule.onNodeWithText(refreshedTitle).performTouchInput { longClick() }
            assertTrue(composeRule.onAllNodesWithText("刷新所选书籍").fetchSemanticsNodes().isEmpty())
            assertEquals("The folder and its book operations must not pull membership", 1, pulls.get())
            offline.set(true)
            composeRule.onNodeWithContentDescription("退出选择").performClick()
            composeRule.onNodeWithText(refreshedTitle).performClick()
            composeRule.onNodeWithText(refreshedTitle).assertIsDisplayed()
            main {
                val detail = requireNotNull(detailReference.get())
                assertEquals(listOf(initialChapter, latestChapter), (detail.directoryState as SourceBookState.Content).value.chapters)
            }
            assertEquals(1, pulls.get())
            pressBack()
            composeRule.waitUntil(10_000) { composeRule.onNodeWithTag(bookTag).isDisplayed() }
            // A fresh entry has no retained display. It must recover the updated group from Room offline.
            val priorEntry = composeRule.runOnIdle { requireNotNull(navReference.get().currentBackStackEntry) }
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            composeRule.runOnIdle { mounted.value = true }
            composeRule.waitUntil(10_000) { composeRule.onNodeWithText(refreshedTitle).isDisplayed() }
            composeRule.runOnIdle { assertTrue(navReference.get().currentBackStackEntry !== priorEntry) }
            composeRule.onNodeWithTag("library-book-${other.identity.storageKey}").assertDoesNotExist()
            assertPaintedCover(Color.Green)
            assertEquals(1, pulls.get())
            offline.set(false)
            currentBooks.set(listOf(other))
            composeRule.onNodeWithContentDescription("刷新列表").performClick()
            composeRule.waitUntil(10_000) { composeRule.onNodeWithText("网站收藏为空").isDisplayed() }
            composeRule.onNodeWithTag(bookTag).assertDoesNotExist()
            folderExists.set(false)
            composeRule.onNodeWithContentDescription("刷新列表").performClick()
            composeRule.waitUntil(10_000) { composeRule.onNodeWithText(context.getString(R.string.remote_mirror_source_cause)).isDisplayed() }
            composeRule.onNodeWithText("网站收藏为空").assertDoesNotExist()
            composeRule.onNodeWithTag("library-book-${other.identity.storageKey}").assertDoesNotExist()
            assertEquals(3, pulls.get())
        } finally {
            finishRefresh.complete(Unit)
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { try { models.clear(); flow.close() } finally { coverCache.clear() } }
        }
    }

    @Test
    fun originalOptionEpochRetiresOrdinaryHomeAndLegacyPullBeforeSharedLaneDispatch() = runBlocking {
        val packageInfo = installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        for (operation in listOf("home", "favorites-source", "favorites-pull")) {
            val holderEntered = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()
            val childEntered = CompletableDeferred<Unit>()
            val holderRequests = CopyOnWriteArrayList<HostHttpRequest>()
            val childRequests = CopyOnWriteArrayList<HostHttpRequest>()
            fun response(request: HostHttpRequest) = HostHttpResponse(200, request.url,
                HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8"),
                "<html><body>Controlled lane response</body></html>".toByteArray())
            val holderWire = HostHttpTransport { request ->
                holderRequests += request
                holderEntered.complete(Unit)
                releaseHolder.await()
                response(request)
            }
            val childWire = HostHttpTransport { request -> childRequests += request; response(request) }
            val occupying = SourceExtensionClient.open(packageInfo, SourceGatewayFactory.create(context, packageInfo, holderWire, directActionTokens))
            val flow = controller { pkg ->
                val delegate = ExtensionSourceFlowSession(
                    SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, childWire, directActionTokens)),
                    { error("Retired read must not open verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg),
                    SourceGatewayFactory.credentialStorageRevision(context, pkg),
                )
                object : SourceFlowSession by delegate {
                    override suspend fun home(selectedFilters: Map<String, String>, cursor: String?, offlineOnly: Boolean, admission: (suspend () -> Unit)?): org.tsuyomi.shared.sourcecontract.SourceHomePage {
                        childEntered.complete(Unit)
                        return delegate.home(selectedFilters, cursor, offlineOnly, admission)
                    }
                    override suspend fun listRemoteLibrary(cursor: String?, admission: (suspend () -> Unit)?): RemoteLibraryPage {
                        childEntered.complete(Unit)
                        return delegate.listRemoteLibrary(cursor, admission)
                    }
                }
            }
            try {
                flow.openHome(packageInfo)
                val retained = flow.remoteMirrorSnapshot(packageInfo)
                val holder = async { runCatching { occupying.home() } }
                withTimeout(5_000) { holderEntered.await() }
                val pending = async {
                    if (operation == "home") flow.loadHome(emptyMap(), useNormalizedCache = false)
                    else flow.refreshRemoteLibrarySnapshot(packageInfo)
                }
                withTimeout(5_000) { childEntered.await() }
                assertFalse(pending.isCompleted)
                if (operation == "favorites-pull") {
                    library.setFavoritesPullEnabled(sourceId, false)
                    library.setFavoritesPullEnabled(sourceId, true)
                    flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = false, favoritesPullChanged = true)
                } else {
                    library.setSourceEnabled(sourceId, false)
                    library.setSourceEnabled(sourceId, true)
                    flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                }
                releaseHolder.complete(Unit)
                withTimeout(5_000) { holder.await(); pending.await() }
                assertEquals("$operation must retire before child transport, not only reject its response", 0, childRequests.size)
                assertEquals(1, holderRequests.size)
                assertEquals(retained, flow.remoteMirrorSnapshot(packageInfo))
            } finally {
                releaseHolder.complete(Unit)
                occupying.close()
                flow.close()
            }
        }
    }

    @Test
    fun queuedRefreshCannotAdoptNewPullEpochAfterOffOn() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val retainedBook = summary(sourceId, "retained-before-queue", "Retained mirror")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val capturedEpoch = CompletableDeferred<Unit>()
        val initialPolicySeen = AtomicBoolean()
        var hold = false
        var reads = 0
        val flow = controller {
            FakeSession(listRemote = {
                reads++
                if (hold) {
                    started.complete(Unit)
                    release.await()
                }
                RemoteLibraryPage(listOf(retainedBook), null, true)
            })
        }
        try {
            flow.open(packageInfo)
            assertTrue(flow.refreshRemoteLibrarySnapshot(packageInfo) is RemoteLibrarySnapshotRefreshResult.Success)
            val retained = requireNotNull(flow.remoteMirrorSnapshot(packageInfo))
            hold = true
            val running = async { flow.refreshRemoteLibrarySnapshot(packageInfo) }
            withTimeout(5_000) { started.await() }
            queryObserver = { sql ->
                if (sql.startsWith("SELECT", ignoreCase = true)) {
                    if (sql.contains("FROM source_remote_policy", ignoreCase = true)) initialPolicySeen.set(true)
                    if (sql.contains("FROM source_availability", ignoreCase = true) && initialPolicySeen.get()) capturedEpoch.complete(Unit)
                }
            }
            val queued = async { flow.refreshRemoteLibrarySnapshot(packageInfo) }
            withTimeout(5_000) { capturedEpoch.await() }
            assertFalse(queued.isCompleted)
            library.setFavoritesPullEnabled(sourceId, false)
            library.setFavoritesPullEnabled(sourceId, true)
            flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = false, favoritesPullChanged = true)
            release.complete(Unit)
            assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("source-changed"), withTimeout(5_000) { running.await() })
            assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("source-changed"), withTimeout(5_000) { queued.await() })
            assertEquals(2, reads)
            assertEquals(retained, flow.remoteMirrorSnapshot(packageInfo))
        } finally {
            queryObserver = null
            release.complete(Unit)
            flow.close()
        }
    }

    @Test
    fun disablingOneSourceDoesNotRetireSiblingMirrorPublicationOrLocalData() = runBlocking {
        val disabledPackage = installFixture()
        val disabledId = disabledPackage.manifest.sourceId.value
        val sibling = installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val siblingId = sibling.manifest.sourceId.value
        val retained = summary(disabledId, "local-retained", "Retained local data")
        val siblingBook = summary(siblingId, "sibling", "Independent mirror")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val flow = controller {
            FakeSession(
                listRemote = {
                    reads++
                    started.complete(Unit)
                    release.await()
                    RemoteLibraryPage(listOf(siblingBook), null, true)
                },
                targetsResult = { org.tsuyomi.shared.sourcecontract.RemoteLibraryTargetsResult(siblingId, emptyList()) },
            )
        }
        try {
            library.addToLibrary(LibraryBook(retained.identity, retained.title, SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME))
            val siblingPolicy = requireNotNull(library.sourceRemotePolicy(siblingId))
            flow.open(sibling)
            val refresh = async { flow.refreshRemoteLibrarySnapshot(sibling) }
            withTimeout(5_000) { started.await() }
            library.setSourceEnabled(disabledId, false)
            library.setFavoritesPullEnabled(disabledId, false)
            flow.sourceOptionsChanged(disabledId, sourceEnabledChanged = true, favoritesPullChanged = true)
            release.complete(Unit)
            assertTrue(refresh.await() is RemoteLibrarySnapshotRefreshResult.Success)
            assertEquals(listOf(siblingBook.identity), requireNotNull(flow.remoteMirrorSnapshot(sibling)).books.map { it.book.identity })
            assertEquals(siblingPolicy, library.sourceRemotePolicy(siblingId))
            assertTrue(library.libraryEntry(retained.identity)?.localMembership == true)
            assertEquals(1, reads)
        } finally {
            release.complete(Unit)
            flow.close()
        }
    }

    @Test
    fun disabledPullAndRetryMakeZeroTransportAndKeepLocalCopyUsable() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val selected = summary(sourceId, "local-disabled", "Retained local COPY")
        library.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(
            sourceId, packageInfo.manifest.displayName,
            listOf(RemoteMirrorBookSnapshot(LibraryBook(selected.identity, selected.title, SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME), null)),
            emptyList(), SOURCE_FLOW_TEST_TIME, durableOwner = SourceGatewayFactory.durableOwner(context, packageInfo),
        ))
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val wire = object : HostHttpTransport {
            override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
                requests += request
                error("Disabled mirror pull must not reach transport")
            }
        }
        val flow = controller { pkg ->
            ExtensionSourceFlowSession(
                SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens)),
                { error("Disabled pull must not open verification") },
                SourceGatewayFactory.searchCredentialAuthority(context, pkg),
                SourceGatewayFactory.credentialStorageRevision(context, pkg),
            )
        }
        try {
            flow.open(packageInfo)
            val retained = requireNotNull(flow.remoteMirrorSnapshot(packageInfo))
            library.setFavoritesPullEnabled(sourceId, false)
            flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = false, favoritesPullChanged = true)
            repeat(2) {
                assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("favorites-pull-disabled"), flow.refreshRemoteLibrarySnapshot(packageInfo))
                assertEquals(RemoteLibraryPullResult.Failure("favorites-pull-disabled"), flow.pullRemoteLibrary(packageInfo))
            }
            library.setSourceEnabled(sourceId, false)
            flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
            assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("source-disabled"), flow.refreshRemoteLibrarySnapshot(packageInfo))
            assertEquals(retained, flow.remoteMirrorSnapshot(packageInfo))
            assertEquals(selected.identity, retained.books.single().book.identity)
            assertEquals(RemoteLibraryCopyResult(1, 1), flow.copyRemoteLibraryToLocal(packageInfo, listOf(selected)))
            assertTrue(library.libraryEntry(selected.identity)?.localMembership == true)
            library.setSourceEnabled(sourceId, true)
            library.setFavoritesPullEnabled(sourceId, true)
            flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = true)
            assertTrue("Changing either option never starts a request", requests.isEmpty())
            assertTrue(library.libraryEntry(selected.identity)?.localMembership == true)
        } finally { flow.close() }
    }

    @Test
    fun optionOffOnDuringFinalTargetReadCannotReplaceRetainedMirror() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val retainedBook = summary(sourceId, "retained", "Retained mirror")
        val lateBook = summary(sourceId, "late", "Retired response")
        var late = false
        var targetStarted = CompletableDeferred<Unit>()
        var releaseTarget = CompletableDeferred<Unit>()
        var reads = 0
        val flow = controller {
            FakeSession(
                listRemote = {
                    reads++
                    RemoteLibraryPage(listOf(if (late) lateBook else retainedBook), null, true)
                },
                targetsResult = {
                    if (late) {
                        targetStarted.complete(Unit)
                        releaseTarget.await()
                    }
                    org.tsuyomi.shared.sourcecontract.RemoteLibraryTargetsResult(sourceId, emptyList())
                },
            )
        }
        try {
            flow.open(packageInfo)
            assertTrue(flow.refreshRemoteLibrarySnapshot(packageInfo) is RemoteLibrarySnapshotRefreshResult.Success)
            val retained = requireNotNull(flow.remoteMirrorSnapshot(packageInfo))
            late = true
            for (sourceOption in listOf(false, true)) {
                targetStarted = CompletableDeferred()
                releaseTarget = CompletableDeferred()
                val refresh = async { flow.refreshRemoteLibrarySnapshot(packageInfo) }
                withTimeout(5_000) { targetStarted.await() }
                if (sourceOption) {
                    library.setSourceEnabled(sourceId, false)
                    library.setSourceEnabled(sourceId, true)
                } else {
                    library.setFavoritesPullEnabled(sourceId, false)
                    library.setFavoritesPullEnabled(sourceId, true)
                }
                flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = sourceOption, favoritesPullChanged = !sourceOption)
                releaseTarget.complete(Unit)
                assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("source-changed"), refresh.await())
                assertEquals(retained, flow.remoteMirrorSnapshot(packageInfo))
                assertNull(library.book(lateBook.identity))
            }
            assertEquals(3, reads)
        } finally {
            releaseTarget.complete(Unit)
            flow.close()
        }
    }

    @Test
    fun optionOffOnBetweenPagesStopsContinuationWithoutRetiringSameValuePull() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        var firstPageStarted = CompletableDeferred<Unit>()
        var releaseFirstPage = CompletableDeferred<Unit>()
        var reads = 0
        val flow = controller {
            FakeSession(listRemote = { cursor ->
                reads++
                if (cursor == null) {
                    firstPageStarted.complete(Unit)
                    releaseFirstPage.await()
                    RemoteLibraryPage(listOf(summary(sourceId, "first", "First")), "second", false)
                } else RemoteLibraryPage(listOf(summary(sourceId, "second", "Second")), null, true)
            })
        }
        try {
            flow.open(packageInfo)
            for (sourceOption in listOf(false, true)) {
                firstPageStarted = CompletableDeferred()
                releaseFirstPage = CompletableDeferred()
                val pull = async { flow.pullRemoteLibrary(packageInfo) }
                withTimeout(5_000) { firstPageStarted.await() }
                if (sourceOption) {
                    library.setSourceEnabled(sourceId, false)
                    library.setSourceEnabled(sourceId, true)
                } else {
                    library.setFavoritesPullEnabled(sourceId, false)
                    library.setFavoritesPullEnabled(sourceId, true)
                }
                releaseFirstPage.complete(Unit)
                assertEquals(RemoteLibraryPullResult.Failure("source-changed"), pull.await())
            }
            assertEquals(2, reads)
            firstPageStarted = CompletableDeferred()
            releaseFirstPage = CompletableDeferred()
            val unchanged = async { flow.pullRemoteLibrary(packageInfo) }
            withTimeout(5_000) { firstPageStarted.await() }
            library.setSourceEnabled(sourceId, true)
            library.setFavoritesPullEnabled(sourceId, true)
            releaseFirstPage.complete(Unit)
            assertTrue(unchanged.await() is RemoteLibraryPullResult.Success)
            assertEquals(4, reads)
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            releaseFirstPage.complete(Unit)
            flow.close()
        }
    }

    @Test
    fun signedFixturePullCopiesLocallyOnlyAfterExplicitCommand() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val controller = controller()
        try {
            controller.open(packageInfo)
            val pull = controller.refreshRemoteLibrarySnapshot(packageInfo) as RemoteLibrarySnapshotRefreshResult.Success
            assertEquals(setOf("1234", "5678"), pull.books.map { it.identity.remoteBookId }.toSet())
            assertTrue(library.libraryEntries().isEmpty())
            assertEquals(RemoteLibraryCopyResult(total = 2, added = 2), controller.copyRemoteLibraryToLocal(packageInfo, pull.books))
            assertEquals(setOf("1234", "5678"), library.libraryEntries().map { (it.book.identity as org.tsuyomi.shared.model.BookIdentity.Remote).remoteBookId }.toSet())

            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            val selected = summary(sourceId, "9999", "远程直加测试")
            controller.selectBook(selected)

            assertEquals(RemoteAddUiResult.Unresolved, controller.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME.plusSeconds(1)))
            assertFalse(library.libraryEntry(selected.identity)?.localMembership == true)
            assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(sourceId, selected.identity.remoteBookId,
                SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
        } finally {
            controller.close()
        }
    }

    @Test
    fun packageOwnerChangeDuringPaginationRejectsWholeMerge() = runBlocking {
        val packageInfo = installFixture()
        val secondPageStarted = CompletableDeferred<Unit>()
        val releaseSecondPage = CompletableDeferred<Unit>()
        val firstSession = FakeSession(
            listRemote = { cursor ->
                if (cursor == null) {
                    RemoteLibraryPage(listOf(summary(packageInfo.manifest.sourceId.value, "1001", "第一页")), "page-2", false)
                } else {
                    secondPageStarted.complete(Unit)
                    releaseSecondPage.await()
                    RemoteLibraryPage(listOf(summary(packageInfo.manifest.sourceId.value, "1002", "第二页")), null, true)
                }
            },
        )
        val replacementSession = FakeSession()
        val controller = controller { candidate ->
            if (candidate.packageSha256 == packageInfo.packageSha256) firstSession else replacementSession
        }
        try {
            val pull = async { controller.pullRemoteLibrary(packageInfo) }
            withTimeout(5_000) { secondPageStarted.await() }
            controller.open(packageInfo.withPackageSha256(alternateSha(packageInfo.packageSha256)))
            releaseSecondPage.complete(Unit)

            assertEquals(RemoteLibraryPullResult.Failure("source-changed"), pull.await())
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            releaseSecondPage.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun paginationNeverContinuesOnReplacementPackageClient() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val firstPageStarted = CompletableDeferred<Unit>()
        val releaseFirstPage = CompletableDeferred<Unit>()
        var replacementReads = 0
        val firstSession = FakeSession(
            listRemote = { cursor ->
                if (cursor == null) {
                    firstPageStarted.complete(Unit)
                    releaseFirstPage.await()
                    RemoteLibraryPage(listOf(summary(sourceId, "1003", "旧来源第一页")), "next", false)
                } else {
                    error("Captured source should be fenced before requesting another page")
                }
            },
        )
        val replacementSession = FakeSession(
            listRemote = {
                replacementReads++
                RemoteLibraryPage(listOf(summary(sourceId, "1004", "替换来源")), null, true)
            },
        )
        val controller = controller { candidate ->
            if (candidate.packageSha256 == packageInfo.packageSha256) firstSession else replacementSession
        }
        try {
            val pull = async { controller.pullRemoteLibrary(packageInfo) }
            withTimeout(5_000) { firstPageStarted.await() }
            controller.open(packageInfo.withPackageSha256(alternateSha(packageInfo.packageSha256)))
            releaseFirstPage.complete(Unit)

            assertEquals(RemoteLibraryPullResult.Failure("source-changed"), pull.await())
            assertEquals(0, replacementReads)
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            releaseFirstPage.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun paginationNeverSwitchesToReopenedLoginClient() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val firstPageStarted = CompletableDeferred<Unit>()
        val releaseFirstPage = CompletableDeferred<Unit>()
        var opens = 0
        var reopenedReads = 0
        val firstSession = FakeSession(
            listRemote = { cursor ->
                if (cursor == null) {
                    firstPageStarted.complete(Unit)
                    releaseFirstPage.await()
                    RemoteLibraryPage(listOf(summary(sourceId, "1005", "登录前第一页")), "next", false)
                } else {
                    error("Captured session should be fenced before requesting another page")
                }
            },
        )
        val reopenedSession = FakeSession(
            listRemote = {
                reopenedReads++
                RemoteLibraryPage(listOf(summary(sourceId, "1006", "登录后替换会话")), null, true)
            },
        )
        val controller = controller {
            if (opens++ == 0) firstSession else reopenedSession
        }
        try {
            val pull = async { controller.pullRemoteLibrary(packageInfo) }
            withTimeout(5_000) { firstPageStarted.await() }
            controller.sourceBecameUnavailable()
            controller.open(packageInfo)
            releaseFirstPage.complete(Unit)

            assertEquals(RemoteLibraryPullResult.Failure("source-changed"), pull.await())
            assertEquals(0, reopenedReads)
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            releaseFirstPage.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun sourceRevocationBeforeFinalMergeRejectsWholeMerge() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val secondPageStarted = CompletableDeferred<Unit>()
        val releaseSecondPage = CompletableDeferred<Unit>()
        val session = FakeSession(
            listRemote = { cursor ->
                if (cursor == null) {
                    RemoteLibraryPage(listOf(summary(sourceId, "2001", "第一页")), "page-2", false)
                } else {
                    secondPageStarted.complete(Unit)
                    releaseSecondPage.await()
                    RemoteLibraryPage(listOf(summary(sourceId, "2002", "第二页")), null, true)
                }
            },
        )
        val controller = controller { session }
        try {
            val pull = async { controller.pullRemoteLibrary(packageInfo) }
            withTimeout(5_000) { secondPageStarted.await() }
            val availability = requireNotNull(library.sourceAvailability(sourceId))
            library.setSourceAvailability(sourceId, availability.verifiedVersion, false, availability.generation + 1)
            releaseSecondPage.complete(Unit)

            assertEquals(RemoteLibraryPullResult.Failure("source-changed"), pull.await())
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            releaseSecondPage.complete(Unit)
            controller.close()
        }
    }
    @Test
    fun duplicateCursorPreservesRetainedMirrorAndUnresolvedReconciliation() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val retained = summary(sourceId, "retained-before-rejection", "保留的网站收藏")
        val positive = summary(sourceId, "positive-after-rejection", "本次观察到的收藏")
        putCredential(sourceId)
        var rejectSnapshot = false
        var partial = false
        var page = 0
        val controller = controller {
            FakeSession(
                listRemote = {
                    if (partial) RemoteLibraryPage(listOf(positive), null, true, membershipComplete = false)
                    else if (!rejectSnapshot) RemoteLibraryPage(listOf(retained), null, true) else {
                        page++
                        RemoteLibraryPage(listOf(summary(sourceId, "$page", "收藏 $page")), "duplicate", false)
                    }
                },
            )
        }
        try {
            controller.open(packageInfo)
            assertTrue(controller.refreshRemoteLibrarySnapshot(packageInfo) is RemoteLibrarySnapshotRefreshResult.Success)
            val mirrorBefore = requireNotNull(controller.remoteMirrorSnapshot(packageInfo))
            assertEquals(listOf(retained.identity), mirrorBefore.books.map { it.book.identity })
            val durableOwner = SourceGatewayFactory.durableOwner(context, packageInfo)
            val recordId = library.beginRemoteMutation(org.tsuyomi.core.database.RemoteMutationRequest(
                mirrorBefore.books.single().book,
                operation = "ADD", packageDigest = packageInfo.packageSha256, packageVersion = packageInfo.manifest.version.original,
                capabilitySetFingerprint = requireNotNull(library.sourceRemotePolicy(sourceId)).capabilitySetFingerprint,
                registryGeneration = requireNotNull(library.sourceAvailability(sourceId)).generation,
                startedAt = SOURCE_FLOW_TEST_TIME, pinLocalBook = false, durableOwner = durableOwner))
            assertTrue(library.transitionRemoteMutation(recordId, RemoteReconciliationState.PENDING_USER_ACTION,
                RemoteReconciliationState.IN_FLIGHT, SOURCE_FLOW_TEST_TIME))
            assertTrue(library.transitionRemoteMutation(recordId, RemoteReconciliationState.IN_FLIGHT,
                RemoteReconciliationState.UNRESOLVED, SOURCE_FLOW_TEST_TIME))
            val reconciliationBefore = requireNotNull(library.bookReconciliation(sourceId, retained.identity.remoteBookId, durableOwner))
            rejectSnapshot = true
            assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("duplicate-cursor"), controller.refreshRemoteLibrarySnapshot(packageInfo))
            assertEquals(2, page)
            assertEquals("Rejected partial pages cannot replace a prior complete Room mirror", mirrorBefore, controller.remoteMirrorSnapshot(packageInfo))
            assertEquals("Rejected traversal cannot reconcile the earlier write", reconciliationBefore,
                library.bookReconciliation(sourceId, retained.identity.remoteBookId, durableOwner))
            partial = true
            val route = SourceRemoteLibraryRouteOwner(controller, { packageInfo }, SavedStateHandle())
            route.restore(sourceId)
            route.refresh()
            assertEquals(setOf(retained.identity, positive.identity), route.books.map { it.identity }.toSet())
            assertFalse(route.canCopyMirror())
            assertNull(route.requestCopy())
            assertFalse(requireNotNull(controller.remoteMirrorSnapshot(packageInfo)).membershipComplete)
            assertEquals(reconciliationBefore, library.bookReconciliation(sourceId, retained.identity.remoteBookId, durableOwner))
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test
    fun endlesslyEmptyContinuationIsBoundedWithoutLocalWrites() = runBlocking {
        val packageInfo = installFixture()
        var page = 0
        val controller = controller {
            FakeSession(listRemote = { RemoteLibraryPage(emptyList(), "page-${++page}", false) })
        }
        try {
            controller.open(packageInfo)
            assertEquals(RemoteLibraryPullResult.Failure("page-limit"), controller.pullRemoteLibrary(packageInfo))
            assertEquals(5_000, page)
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test
    fun recordLimitIsRejectedWithoutLocalWrites() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        var page = 0
        val controller = controller {
            FakeSession(
                listRemote = {
                    page++
                    val start = (page - 1) * 100 + 1
                    val count = if (page == 51) 1 else 100
                    val records = (start until start + count).map { summary(sourceId, it.toString(), "收藏 $it") }
                    RemoteLibraryPage(records, if (page == 51) null else "records-$page", page == 51)
                },
            )
        }
        try {
            controller.open(packageInfo)
            assertEquals(RemoteLibraryPullResult.Failure("record-limit"), controller.pullRemoteLibrary(packageInfo))
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test
    fun aggregateLimitIsRejectedWithoutLocalWrites() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val oversized = summary(sourceId, "oversized", "超大收藏").copy(
            canonicalUrl = "https://www.wenku8.net/book/" + "a".repeat(2_048),
        )
        val controller = controller {
            FakeSession(listRemote = { RemoteLibraryPage(listOf(oversized), null, true) })
        }
        try {
            controller.open(packageInfo)
            assertEquals(
                RemoteLibraryPullResult.Failure("aggregate-limit"),
                controller.pullRemoteLibrary(packageInfo, aggregateLimitBytes = 1_024),
            )
            assertTrue(library.libraryEntries().isEmpty())
        } finally {
            controller.close()
        }
    }

    private fun awaitOpenedBook(nav: NavHostController, detail: AtomicReference<SourceDetailRouteOwner>,
        identity: BookIdentity, title: String, anchoredDirectory: Boolean = false) {
        composeRule.waitUntil(15_000) {
            composeRule.runOnIdle {
                if (nav.currentDestination?.route != Routes.Detail) return@runOnIdle false
                val current = detail.get() ?: return@runOnIdle false
                val metadata = current.state
                val directory = current.directoryState
                assertFalse("Metadata failed: ${(metadata as? SourceBookState.Failure)?.code}", metadata is SourceBookState.Failure)
                assertFalse("Directory failed: ${(directory as? SourceBookState.Failure)?.code}", directory is SourceBookState.Failure)
                if (metadata !is SourceBookState.Content || directory !is SourceBookState.Content) return@runOnIdle false
                assertEquals(identity, metadata.value.summary.identity)
                assertEquals(identity, directory.value.bookIdentity)
                true
            }
        }
        composeRule.onNodeWithTag("detail-identity-module").assertIsDisplayed()
        // A directory admitted first keeps its visible chapter stationary as metadata grows.
        // Inspect the exact title within Detail; never reposition the returning mirror.
        if (anchoredDirectory && !composeRule.onNodeWithText(title).isDisplayed()) {
            composeRule.onNodeWithTag("detail-title-flow", useUnmergedTree = true).performScrollTo()
        }
        composeRule.onNodeWithText(title).assertIsDisplayed()
    }

    @Test
    fun signedEsjFavoriteMirrorReturnsToScrolledBookWithoutWebsiteWrites() {
        val sourceId = "org.tsuyomi.esjzone"
        val ids = (24680..24719).map { it.toString() }
        val rows = ids.joinToString("") { id ->
            """<tr><td><div class="product-info"><div class="product-title"><a href="/detail/$id.html">Controlled $id</a></div></div></td></tr>"""
        }
        val pulls = java.util.concurrent.atomic.AtomicInteger()
        withEsjRoute(Routes.libraryMirror(sourceId), ids.associateWith { "91" }, page = { path ->
            when (path) {
                "/my/view" -> ""
                "/my/favorite/udate/1" -> {
                    pulls.incrementAndGet()
                    """<div class="table-responsive"><table><tbody>$rows</tbody></table></div><ul class="pagination"><li class="active"><a href="/my/favorite/udate/1">1</a></li><li class="disabled"><span>下一頁</span></li></ul>"""
                }
                else -> error("Unexpected favorites request")
            }
        }) { nav, flow, detail ->
            val deepIndex = 24
            val target = BookIdentity.Remote(sourceId, ids[deepIndex])
            val firstTag = "library-book-${BookIdentity.Remote(sourceId, ids.first()).storageKey}"
            composeRule.waitUntil(15_000) { composeRule.onNodeWithTag(firstTag).isDisplayed() }
            composeRule.runOnIdle {
                assertEquals(ids.toSet(), flow.modern.favorites.map { it.identity.remoteBookId }.toSet())
                assertFalse(flow.modern.working)
            }
            checkMirrorReturn(composeRule, nav, firstTag, "library-book-${target.storageKey}", deepIndex, "Z") {
                awaitOpenedBook(nav, detail, target, "Controlled ${target.remoteBookId}")
            }
            assertEquals("A fresh mirror must not pull on Back", 1, pulls.get())
        }
    }

    @Test
    fun signedEsjHistoryReturnKeepsRowsStableAndOpensSecondBookDuringRefresh() {
        val chapters = linkedMapOf("24680" to "91", "13579" to "7", "11223" to "6", "97531" to "4", "88442" to "5")
        val rows = chapters.entries.joinToString("") { (id, chapter) ->
            """<tr><td class="product-title"><a href="/detail/$id.html">Controlled $id</a></td><td class="book-ep"><a href="https://www.esjzone.one/forum/$id/$chapter.html">Chapter $chapter</a></td></tr>"""
        }
        val history = """<div class="table-responsive"><table><tbody>$rows</tbody></table></div>"""
        val pending = AtomicReference<CompletableDeferred<String?>?>()
        withEsjRoute(Routes.SourceHistory, chapters, page = { path ->
            check(path == "/my/view")
            val response = pending.getAndSet(null)
            if (response == null) history else withContext(NonCancellable) { withTimeout(15_000) { response.await() } }
        }) { nav, flow, detail ->
            fun card(id: String) = composeRule.onNode(hasText("Controlled $id") and hasText("Chapter ${chapters.getValue(id)}") and hasClickAction())
            fun bounds() = listOf("24680", "13579").map { card(it).assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot }
            composeRule.waitUntil(15_000) { card("13579").isDisplayed() && !flow.modern.working }
            val origin = composeRule.runOnIdle { requireNotNull(nav.currentBackStackEntry) }
            val original = bounds()
            runBlocking { assertTrue(library.readerHistoryEntries().isEmpty()) }
            composeRule.onNodeWithText(context.getString(R.string.modern_source_import_missing)).performClick()
            composeRule.waitUntil(15_000) { flow.modern.historyImportResult?.importedCount == chapters.size }
            assertEquals(original, bounds())
            fun returnWithHeldPage(action: (CompletableDeferred<String?>) -> Unit) {
                card("24680").performTouchInput { click() }
                awaitOpenedBook(nav, detail, BookIdentity.Remote("org.tsuyomi.esjzone", "24680"), "Controlled 24680")
                val response = CompletableDeferred<String?>()
                pending.set(response)
                try {
                    pressBack()
                    composeRule.waitUntil(10_000) { pending.get() == null && card("13579").isDisplayed() }
                    composeRule.runOnIdle {
                        assertEquals(origin, nav.currentBackStackEntry)
                        assertTrue(flow.modern.working)
                    }
                    assertEquals(original, bounds())
                    action(response)
                } finally {
                    response.complete(history)
                }
            }
            for (success in listOf(true, false)) {
                returnWithHeldPage { response ->
                    val previous = composeRule.runOnIdle { requireNotNull(flow.modern.historyObservedAt) }
                    response.complete(if (success) history else null)
                    composeRule.waitUntil(15_000) { !flow.modern.working }
                    composeRule.runOnIdle {
                        if (success) {
                            assertNull(flow.modern.failure)
                            assertTrue(requireNotNull(flow.modern.historyObservedAt) > previous)
                        } else {
                            assertEquals(SourceFailureCodeV1.MALFORMED.wireValue, flow.modern.failure)
                            assertEquals(previous, flow.modern.historyObservedAt)
                        }
                    }
                    assertEquals(original, bounds())
                }
            }
            returnWithHeldPage { response ->
                val second = BookIdentity.Remote("org.tsuyomi.esjzone", "13579")
                // Reuse the original screen position, not an accessibility action on the refreshed node.
                composeRule.onRoot().performTouchInput { click(original[1].center) }
                composeRule.waitUntil(10_000) {
                    composeRule.runOnIdle { nav.currentDestination?.route == Routes.Detail && flow.selectedBook?.identity == second }
                }
                response.complete(history.replace("Controlled 13579", "Late title"))
                awaitOpenedBook(nav, detail, second, "Controlled 13579")
                composeRule.onNodeWithText("Chapter 7").assertIsDisplayed()
                composeRule.runOnIdle {
                    assertEquals(origin, nav.previousBackStackEntry)
                    assertFalse(flow.modern.history.any { it.summary.title == "Late title" })
                }
            }
            runBlocking {
                assertEquals(chapters.keys.map { BookIdentity.Remote("org.tsuyomi.esjzone", it) }.toSet(),
                    library.readerHistoryEntries().map { it.book.identity }.toSet())
            }
        }
    }

    private fun withEsjRoute(start: String, chapters: Map<String, String>, page: suspend (String) -> String?,
        exercise: (NavHostController, SourceFlowController, AtomicReference<SourceDetailRouteOwner>) -> Unit) {
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        val installed = runBlocking { installCredentialBoundEsjFixture() }
        val sourceId = installed.manifest.sourceId.value
        assertEquals("org.tsuyomi.esjzone", sourceId)
        assertTrue(installed.publisherFingerprint != null && installed.sourcePolicy?.history != null)
        assertEquals("credential-bound", installed.sourcePolicy?.favorites?.writeIdentity?.mode)
        val cookie = "fixture_session=route-account"
        val account = """<nav class="navbar"><a class="dropdown-toggle" href="/my/view">ControlledRoute<span>3104 EXP</span></a></nav>"""
        val writes = CopyOnWriteArrayList<NetworkMethod>()
        val wire = object : HostHttpTransport, HostNativeSingleHandoffTransport {
            override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
                requireNotNull(request.nativeAcceptance).invoke()
                return execute(request)
            }
            override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
                if (request.method != NetworkMethod.GET) writes += request.method
                require(request.method == NetworkMethod.GET && request.url.host == "www.esjzone.one" && request.url.rawQuery == null)
                check(request.headers["cookie"] == cookie)
                val path = request.url.path
                val content = if (path.startsWith("/detail/")) {
                    val id = path.removePrefix("/detail/").removeSuffix(".html")
                    val chapter = chapters.getValue(id)
                    """<div class="container"><h2>Controlled $id</h2><ul class="book-detail"><li><label>狀態：</label>連載</li></ul><div class="description"><p>Controlled description</p></div><div id="chapterList"><a href="/forum/$id/$chapter.html">Chapter $chapter</a></div></div>"""
                } else page(path)?.let { account + it }
                val html = """<!doctype html><html><head><link rel="canonical" href="https://www.esjzone.one$path"></head><body>${content.orEmpty()}</body></html>"""
                return HostHttpResponse(if (content == null) 503 else 200, request.url,
                    HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8"), html.toByteArray())
            }
        }
        lateinit var flow: SourceFlowController
        flow = controller { pkg ->
            val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
            ExtensionSourceFlowSession(client, { throw AssertionError("Controlled read must not open a browser") },
                SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
        }
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        val application = context.applicationContext as TsuyomiApplication
        val models = ViewModelStore()
        val covers = SourceCoverCache(context)
        val navReference = AtomicReference<NavHostController>()
        val detailReference = AtomicReference<SourceDetailRouteOwner>()
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        lateinit var libraryFlow: LibraryFlowController
        lateinit var localBook: LocalBookFlow
        lateinit var imports: PublicationImportCoordinator
        try {
            main {
                fixtureInstaller.restoreInstalled()
                VerifiedBrowserSessionStore(context).put(SourceCredentialPartition(sourceId, HttpsOrigin("https://www.esjzone.one")),
                    VerifiedBrowserSession(cookie, "fixture-webview-agent/1",
                        cookieInfo = listOf("$cookie; Domain=www.esjzone.one; Path=/; Secure; HttpOnly")))
                libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
                localBook = LocalBookFlow(application, SavedStateHandle()).also { models.put("esj-local", it) }
                imports = PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("esj-imports", it) }
                flow.open(installed)
                if (start == Routes.libraryMirror(sourceId)) {
                    flow.modern.pullFavorites()
                    assertNull(flow.modern.failure)
                }
            }
            composeRule.setContent {
                if (mounted.value) DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    val nav = rememberNavController()
                    navReference.set(nav)
                    val owner = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}) }
                    CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                        TsuyomiWindowSize(400, 800), topBar = { _, _ -> }, navigation = { _, _, _ -> },
                    )) {
                        NavHost(nav, startDestination = start,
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
                                localBook = localBook, publicationImports = imports, sourceHomeList = { false })
                        }
                    }
                } }
            }
            exercise(composeRule.runOnIdle { requireNotNull(navReference.get()) }, flow, detailReference)
            assertTrue("Browsing must not write to the website", writes.isEmpty())
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { try { models.clear(); flow.close() } finally { covers.clear() } }
        }
    }

    /** Original maintained ESJ module/policy, synthetic website HTML, real SDK/controller/Room. */
    @Test
    fun protectedHistoryImportPreservesLocalResumeAndExplicitlyAdoptsOnlySelectedWebsiteChapter() = runBlocking {
        val installed = installCredentialBoundEsjFixture()
        withContext(Dispatchers.Main.immediate) {
            val sourceId = "org.tsuyomi.esjzone"
            assertEquals(sourceId, installed.manifest.sourceId.value)
            assertTrue("Use the signed maintained producer, not an unsigned or JavaScript replacement fixture",
                installed.publisherFingerprint != null)
            assertTrue("Fixture must exercise native history custody, not the legacy fake session",
                installed.sourcePolicy?.history != null && installed.sourcePolicy?.favorites?.writeIdentity?.mode == "credential-bound")
            // The installed shortcut is structural; history must not create account membership.
            assertTrue(library.remoteMirrorSourceRoots().isEmpty())
            val importedCookie = "fixture_session=history-account"
            VerifiedBrowserSessionStore(context).put(
                SourceCredentialPartition(sourceId, HttpsOrigin("https://www.esjzone.one")),
                VerifiedBrowserSession(importedCookie, "fixture-webview-agent/1",
                    cookieInfo = listOf("fixture_session=history-account; Domain=www.esjzone.one; Path=/; Secure; HttpOnly")),
            )
            val historyOwner = SourceGatewayFactory.durableOwner(context, installed)
            val matching = BookIdentity.Remote(sourceId, "24680")
            val changed = BookIdentity.Remote(sourceId, "13579")
            val missing = BookIdentity.Remote(sourceId, "97531")
            val historyOnly = BookIdentity.Remote(sourceId, "11223")
            val notListed = BookIdentity.Remote(sourceId, "88442")
            val websiteChapters = linkedMapOf(matching to "91", changed to "7", historyOnly to "6", missing to "4", notListed to "5")
            val unlistedChapterUrl = "https://www.esjzone.one/forum/86420/4.html"
            val publishedChapterUrl = "https://www.esjzone.one/forum/75310/4.html"
            // Resolve a relative public illustration against the exact admitted chapter URL.
            val illustrationUrl = "https://www.esjzone.one/forum/75310/images/illustration.png"
            val chapterPage = """<!doctype html><html><head><link rel="canonical" href="$publishedChapterUrl"></head><body><div class="col-xl-9"><h2>Chapter 4</h2><div class="forum-content"><p>Original controlled chapter body.</p><img src="images/illustration.png" alt="Controlled illustration" width="2" height="3"></div></div></body></html>"""
            var chapterResponse = 200 to chapterPage
            val illustrationBytes = ByteArrayOutputStream().use { output ->
                val bitmap = Bitmap.createBitmap(2, 3, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(android.graphics.Color.rgb(20, 40, 60))
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                } finally { bitmap.recycle() }
            }
            val exact = ReaderLocator(DocumentIdentity(matching, "91"), "paragraph-3", "e".repeat(64), 12,
                chapterProgress = 0.42, bookProgress = 0.31, capturedAt = SOURCE_FLOW_TEST_TIME)
            val otherChapter = exact.copy(document = DocumentIdentity(changed, "8"), capturedAt = SOURCE_FLOW_TEST_TIME.plusSeconds(60))
            listOf(matching to exact, changed to otherChapter).forEach { (book, locator) ->
                library.saveBook(LibraryBook(book, "Existing ${book.remoteBookId}", SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME))
                library.saveProgress(ReadingProgress(book, locator))
            }
            library.saveBook(LibraryBook(historyOnly, "Previously visited", SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME))
            library.recordReaderVisit(historyOnly, SOURCE_FLOW_TEST_TIME)
            val historyOnlyBefore = requireNotNull(library.readerHistoryEntry(historyOnly))
            assertNull(historyOnlyBefore.progress)
            var lastDirectoryStatus = 503
            var allHistoryChaptersAbsent = false
            var partialDirectoryBook: BookIdentity.Remote? = null
            var onDirectoryRead: (() -> Unit)? = null
            var rotateDirectoryCookie = true
            var anonymous = false
            val expectedHistoryCookie = AtomicReference(importedCookie)
            var directoryCookieRevision = 0
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            class HeldHistoryDirectory(val path: String) {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val returned = CompletableDeferred<Unit>()
            }
            val heldHistoryDirectory = AtomicReference<HeldHistoryDirectory?>(null)
            suspend fun respond(request: HostHttpRequest): HostHttpResponse {
                requests += request
                require(request.method == NetworkMethod.GET && request.url.host == "www.esjzone.one" && request.url.rawQuery == null)
                assertEquals(expectedHistoryCookie.get(), request.headers["cookie"])
                val path = request.url.path
                val html = if (path == "/my/view") {
                    val account = if (anonymous) """<nav class="navbar"><a href="/my/login">登入</a></nav>"""
                        else """<nav class="navbar"><a class="dropdown-toggle" href="/my/view">ControlledHistory<span>3104 EXP</span></a></nav>"""
                    val rows = websiteChapters.entries.joinToString("") { (book, chapter) ->
                        val url = if (book == missing) publishedChapterUrl else "https://www.esjzone.one/forum/${book.remoteBookId}/$chapter.html"
                        """<tr><td class="product-title"><a href="/detail/${book.remoteBookId}.html">Controlled ${book.remoteBookId}</a></td><td class="book-ep"><a href="$url">Chapter $chapter</a></td></tr>"""
                    }
                    """<!doctype html><html><head><link rel="canonical" href="https://www.esjzone.one/my/view"></head><body>$account<div class="table-responsive"><table><tbody>$rows</tbody></table></div></body></html>"""
                } else if (request.url.toString() == publishedChapterUrl) {
                    assertEquals("https://www.esjzone.one/detail/${missing.remoteBookId}.html", request.referrer.toString())
                    chapterResponse.second
                } else {
                    onDirectoryRead?.invoke()
                    val book = websiteChapters.keys.single { path == "/detail/${it.remoteBookId}.html" }
                    val chapter = if (book == notListed || allHistoryChaptersAbsent) "99" else websiteChapters.getValue(book)
                    // The canonical transport parent can differ from the enclosing remote book ID.
                    // Both parsers must agree on that URL; never import the parent as a book alias.
                    val transportParent = if (book == missing) "75310" else book.remoteBookId
                    val unsupportedLink = if (book == partialDirectoryBook)
                        """<a href="https://unrelated.example/novel/1/2345/6789.htm">Unavailable chapter</a>""" else ""
                    """<!doctype html><html><head><link rel="canonical" href="https://www.esjzone.one$path"></head><body><div id="chapterList"><a href="/forum/$transportParent/$chapter.html#content">Chapter $chapter</a>$unsupportedLink</div></body></html>"""
                }
                val headers = if (path == "/my/view" || request.url.toString() == publishedChapterUrl || !rotateDirectoryCookie ||
                    path == "/detail/${notListed.remoteBookId}.html" && lastDirectoryStatus != 200) HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8") else {
                    // Every dependent Directory evolves the same import custody, not foreign lineage.
                    val cookie = "fixture_session=history-directory-${++directoryCookieRevision}"
                    expectedHistoryCookie.set(cookie)
                    HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8",
                        "Set-Cookie" to "$cookie; Path=/; Secure; HttpOnly")
                }
                val status = when {
                    request.url.toString() == publishedChapterUrl -> chapterResponse.first
                    path == "/detail/${notListed.remoteBookId}.html" -> lastDirectoryStatus
                    else -> 200
                }
                val response = HostHttpResponse(status, request.url, headers, html.toByteArray(Charsets.UTF_8))
                val held = heldHistoryDirectory.get()?.takeIf { it.path == path }
                return if (held == null) response else withContext(NonCancellable) {
                    held.entered.complete(Unit)
                    held.release.await()
                    held.returned.complete(Unit)
                    response
                }
            }
            val wire = object : HostHttpTransport, HostNativeSingleHandoffTransport, HostPublicResourceTransport {
                override suspend fun execute(request: HostHttpRequest) = respond(request)
                override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
                    requireNotNull(request.nativeAcceptance).invoke()
                    return respond(request)
                }
                override suspend fun executePublicResource(request: HostHttpRequest): HostHttpResponse {
                    requests += request
                    assertEquals(NetworkMethod.GET, request.method)
                    assertEquals(illustrationUrl, request.url.toString())
                    assertNull(request.referrer)
                    assertTrue(request.headers.keys.none { it.equals("Cookie", true) || it.equals("Authorization", true) || it.equals("Referer", true) })
                    return HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "image/png"), illustrationBytes)
                }
            }
            lateinit var flow: SourceFlowController
            lateinit var client: SourceExtensionClient
            lateinit var gateway: HostNetworkGateway
            flow = controller { pkg ->
                gateway = SourceGatewayFactory.create(context, pkg, wire, directActionTokens)
                client = SourceExtensionClient.open(pkg, gateway,
                    nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("History import must not open browser verification") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            fun savedObservation(): Pair<String, Long> = database.openHelper.readableDatabase.query(
                "SELECT normalized_json, observed_at_epoch_milli FROM protected_source_observations WHERE source_id = ? AND durable_owner = ? AND kind = 'history'",
                arrayOf(sourceId, historyOwner),
            ).use { cursor ->
                check(cursor.moveToFirst())
                cursor.getString(0) to cursor.getLong(1)
            }
            val allDirectoryPaths = websiteChapters.keys.map { "/detail/${it.remoteBookId}.html" }
            try {
                assertTrue(flow.open(installed) in setOf(SourceSessionOpenResult.OPENED, SourceSessionOpenResult.ALREADY_OPEN, SourceSessionOpenResult.PACKAGE_CHANGED))
                val modern = flow.modern
                modern.pullHistory()
                assertNull(modern.failure)
                assertTrue(modern.authenticated)
                assertEquals(websiteChapters.keys.toList(), modern.history.map { it.summary.identity })
                assertEquals(publishedChapterUrl, modern.history.single { it.summary.identity == missing }.chapter.canonicalUrl)
                var mountedHistory = modern.history.toList()
                var mountedObservedAt = modern.historyObservedAt
                // This response proves both the complete History list and its account.
                assertEquals(listOf("/my/view"), requests.map { it.url.path })
                assertNull(library.progress(missing)) // Merely reviewing website history never imports it.
                var observation = savedObservation()
                assertEquals(requireNotNull(modern.historyObservedAt).toEpochMilli(), observation.second)
                val persistedItems = JSONArray(observation.first)
                assertEquals(websiteChapters.size, persistedItems.length())
                repeat(persistedItems.length()) { index ->
                    val item = persistedItems.getJSONObject(index)
                    assertTrue("Observation time is not a remote reading time", item.has("remoteReadAt") && item.isNull("remoteReadAt"))
                    if (item.getJSONObject("summary").getJSONObject("identity").getString("remoteBookId") == missing.remoteBookId)
                        assertEquals(publishedChapterUrl, item.getString("chapterUrl"))
                }
                val generation = modern.localPublicationGeneration
                var localChangeNotifications = 0
                val onCommittedLocalChange: suspend () -> Unit = { localChangeNotifications++ }
                var beforeRequests = requests.size
                suspend fun verifyUncommittedHistoryAttempts() {
                    // A hard final-directory response cannot commit the already gathered missing candidate.
                    assertEquals(0, modern.importHistory(onCommittedLocalChange = onCommittedLocalChange))
                    assertEquals(SourceFailureCodeV1.SERVER_UNAVAILABLE.wireValue, modern.failure)
                    assertNull(modern.historyImportResult)
                    assertEquals(0, localChangeNotifications)
                    // The live admitted account from the list is reusable under the same custody.
                    assertEquals(allDirectoryPaths, requests.drop(beforeRequests).map { it.url.path })
                    assertEquals(exact, library.progress(matching)?.locator)
                    assertEquals(otherChapter, library.progress(changed)?.locator)
                    assertNull(library.progress(missing))
                    assertNull(library.book(missing))
                    assertEquals(generation, modern.localPublicationGeneration)
                    assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                    assertNull(library.progress(historyOnly))
                    assertNull(library.progress(notListed))
                    assertNull(library.book(notListed))
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(mountedObservedAt, modern.historyObservedAt)
                    assertEquals(observation, savedObservation())

                    lastDirectoryStatus = 200
                    rotateDirectoryCookie = false
                    val cancellationBooks = websiteChapters.keys.associateWith { library.book(it) }
                    val cancellationProgress = websiteChapters.keys.associateWith { library.progress(it) }
                    // Reject both a known chapter and an absent ID in a partial directory. A partial
                    // final row in the mixed batch must also discard the earlier verified import.
                    for ((partial, adopt) in listOf(missing to missing, notListed to notListed, notListed to null)) {
                        partialDirectoryBook = partial
                        beforeRequests = requests.size
                        assertEquals(0, modern.importHistory(adopt, onCommittedLocalChange))
                        assertEquals(SourceFailureCodeV1.INCOMPLETE.wireValue, modern.failure)
                        assertNull(modern.historyImportResult)
                        val directoryPaths = if (adopt == null) allDirectoryPaths else listOf("/detail/${adopt.remoteBookId}.html")
                        assertEquals(directoryPaths, requests.drop(beforeRequests).map { it.url.path })
                        cancellationBooks.forEach { (book, previous) -> assertEquals(previous, library.book(book)) }
                        cancellationProgress.forEach { (book, previous) -> assertEquals(previous, library.progress(book)) }
                        assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                        assertEquals(generation, modern.localPublicationGeneration)
                        assertEquals(0, localChangeNotifications)
                        assertEquals(mountedHistory, modern.history)
                        assertEquals(mountedObservedAt, modern.historyObservedAt)
                        assertEquals(observation, savedObservation())
                    }
                    partialDirectoryBook = null
                    val cancelledRead = HeldHistoryDirectory("/detail/${notListed.remoteBookId}.html")
                    heldHistoryDirectory.set(cancelledRead)
                    beforeRequests = requests.size
                    val cancelledImport = async { modern.importHistory(onCommittedLocalChange = onCommittedLocalChange) }
                    try {
                        withTimeout(5_000) { cancelledRead.entered.await() }
                        assertNull("The missing candidate is still uncommitted while the last directory is held", library.book(missing))
                        assertNull(library.progress(missing))
                        assertNull(modern.historyImportResult)
                        assertEquals(generation, modern.localPublicationGeneration)
                        cancelledImport.cancel()
                        cancelledRead.release.complete(Unit)
                        withTimeout(5_000) { cancelledRead.returned.await(); cancelledImport.join() }
                        assertTrue(cancelledImport.isCancelled)
                        assertNull("A transport completion after cancellation cannot publish row outcomes", modern.historyImportResult)
                        assertEquals(generation, modern.localPublicationGeneration)
                        assertEquals("An uncommitted cancelled import cannot invalidate Library", 0, localChangeNotifications)
                        cancellationBooks.forEach { (book, previous) -> assertEquals(previous, library.book(book)) }
                        cancellationProgress.forEach { (book, previous) -> assertEquals(previous, library.progress(book)) }
                        assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                        assertEquals(mountedHistory, modern.history)
                        assertEquals(mountedObservedAt, modern.historyObservedAt)
                        assertEquals(observation, savedObservation())
                        assertEquals(allDirectoryPaths, requests.drop(beforeRequests).map { it.url.path })
                    } finally {
                        cancelledRead.release.complete(Unit)
                        cancelledImport.cancel()
                        heldHistoryDirectory.compareAndSet(cancelledRead, null)
                    }

                    val retiredRead = HeldHistoryDirectory("/detail/${matching.remoteBookId}.html")
                    heldHistoryDirectory.set(retiredRead)
                    beforeRequests = requests.size
                    val retiredAdoption = async { modern.importHistory(matching, onCommittedLocalChange = onCommittedLocalChange) }
                    try {
                        withTimeout(5_000) { retiredRead.entered.await() }
                        assertEquals(exact, library.progress(matching)?.locator)
                        assertNull(modern.historyImportResult)
                        flow.sourceBecameUnavailable()
                        assertTrue(modern.history.isEmpty())
                        assertNull(modern.historyImportResult)
                        assertEquals(generation, modern.localPublicationGeneration)
                        retiredRead.release.complete(Unit)
                        withTimeout(5_000) { retiredRead.returned.await(); retiredAdoption.join() }
                        assertTrue(retiredAdoption.isCancelled)
                        assertNull("A retired adoption cannot publish when its held directory eventually returns", modern.historyImportResult)
                        assertTrue(modern.history.isEmpty())
                        assertEquals(generation, modern.localPublicationGeneration)
                        assertEquals("An uncommitted retired adoption cannot invalidate Library", 0, localChangeNotifications)
                        cancellationBooks.forEach { (book, previous) -> assertEquals(previous, library.book(book)) }
                        cancellationProgress.forEach { (book, previous) -> assertEquals(previous, library.progress(book)) }
                        assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                        assertEquals(observation, savedObservation())
                        // The cancelled operation's account custody retired. The still-mounted
                        // History snapshot is not permission to skip fresh account acquisition.
                        assertEquals(listOf("/my/view", "/detail/${matching.remoteBookId}.html"), requests.drop(beforeRequests).map { it.url.path })
                    } finally {
                        retiredRead.release.complete(Unit)
                        retiredAdoption.cancel()
                        heldHistoryDirectory.compareAndSet(retiredRead, null)
                    }
                    // Reopening builds a fresh gateway from the saved browser session, not the retired live jar.
                    expectedHistoryCookie.set(importedCookie)
                    assertEquals(SourceSessionOpenResult.OPENED, flow.open(installed))
                    modern.pullHistory()
                    assertNull(modern.failure)
                    assertNull(modern.historyImportResult)
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(observation.first, savedObservation().first)
                    mountedHistory = modern.history.toList()
                    mountedObservedAt = modern.historyObservedAt
                    observation = savedObservation()
                    rotateDirectoryCookie = true
                }
                verifyUncommittedHistoryAttempts()
                suspend fun verifyMixedRepeatedAndAbsentImports(): ReaderLocator {
                    beforeRequests = requests.size
                    val importStarted = Instant.now()
                    assertEquals(1, modern.importHistory(onCommittedLocalChange = onCommittedLocalChange)) // The UI's missing-only command.
                    val importFinished = Instant.now()
                    assertNull(modern.failure)
                    assertEquals(1, localChangeNotifications)
                    val mixedOutcomes = linkedMapOf(
                        matching to HistoryImportOutcome.PRESERVED,
                        changed to HistoryImportOutcome.PRESERVED,
                        historyOnly to HistoryImportOutcome.PRESERVED,
                        missing to HistoryImportOutcome.IMPORTED,
                        notListed to HistoryImportOutcome.NOT_LISTED,
                    )
                    val mixedResult = requireNotNull(modern.historyImportResult)
                    assertEquals(HistoryImportResult(mixedOutcomes, null, true), mixedResult)
                    assertEquals(1, mixedResult.importedCount)
                    assertEquals(3, mixedResult.preservedCount)
                    assertEquals(1, mixedResult.notListedCount)
                    assertNull("History status belongs to its bound result, not the generic receipt", modern.receipt)
                    assertEquals(allDirectoryPaths, requests.drop(beforeRequests).map { it.url.path })
                    assertEquals(exact, library.progress(matching)?.locator)
                    assertEquals(otherChapter, library.progress(changed)?.locator)
                    assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                    assertNull(library.progress(historyOnly))
                    assertNull(library.book(notListed))
                    assertNull(library.progress(notListed))
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(mountedObservedAt, modern.historyObservedAt)
                    assertEquals(observation, savedObservation())
                    val imported = requireNotNull(library.progress(missing)).locator
                    assertEquals(DocumentIdentity(missing, "4"), imported.document)
                    assertNull(library.book(BookIdentity.Remote(sourceId, "86420")))
                    assertNull(library.book(BookIdentity.Remote(sourceId, "75310")))
                    assertEquals(LocatorPrecision.DEGRADED, imported.precision)
                    assertEquals(0.0, requireNotNull(imported.chapterProgress), 0.0)
                    assertNull(imported.blockId)
                    assertNull(imported.textAnchorDigest)
                    assertNull(imported.characterOffset)
                    assertNull(imported.bookProgress)
                    assertFalse(imported.capturedAt.isBefore(importStarted) || imported.capturedAt.isAfter(importFinished))
                    assertEquals(generation + 1, modern.localPublicationGeneration)
                    onDirectoryRead = { assertNull("A new relevant attempt must hide old outcomes before directory transport", modern.historyImportResult) }

                    beforeRequests = requests.size
                    assertEquals(0, modern.importHistory(onCommittedLocalChange = onCommittedLocalChange))
                    onDirectoryRead = null
                    assertNull(modern.failure)
                    assertEquals(allDirectoryPaths, requests.drop(beforeRequests).map { it.url.path })
                    assertEquals(imported, library.progress(missing)?.locator)
                    assertEquals(generation + 1, modern.localPublicationGeneration)
                    assertEquals(HistoryImportResult(mixedOutcomes + (missing to HistoryImportOutcome.PRESERVED), null, false), modern.historyImportResult)
                    assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(observation, savedObservation())

                    // Even an entirely unmatched complete observation is retained, with no synthetic adoption/import.
                    allHistoryChaptersAbsent = true
                    beforeRequests = requests.size
                    assertEquals(0, modern.importHistory(onCommittedLocalChange = onCommittedLocalChange))
                    assertNull(modern.failure)
                    val allAbsent = HistoryImportResult(websiteChapters.keys.associateWith { HistoryImportOutcome.NOT_LISTED }, null, false)
                    assertEquals(allAbsent, modern.historyImportResult)
                    assertEquals(0, allAbsent.importedCount)
                    assertEquals(0, allAbsent.preservedCount)
                    assertEquals(websiteChapters.size, allAbsent.notListedCount)
                    assertEquals(allDirectoryPaths, requests.drop(beforeRequests).map { it.url.path })
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(mountedObservedAt, modern.historyObservedAt)
                    assertEquals(observation, savedObservation())
                    assertEquals(exact, library.progress(matching)?.locator)
                    assertEquals(otherChapter, library.progress(changed)?.locator)
                    assertEquals(imported, library.progress(missing)?.locator)
                    assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                    assertNull(library.progress(historyOnly))
                    assertNull(library.book(notListed))
                    assertNull(library.progress(notListed))
                    assertEquals(generation + 1, modern.localPublicationGeneration)
                    beforeRequests = requests.size
                    assertEquals(0, modern.importHistory(onCommittedLocalChange = onCommittedLocalChange))
                    assertNull(modern.failure)
                    assertEquals(allAbsent, modern.historyImportResult)
                    assertEquals(allDirectoryPaths, requests.drop(beforeRequests).map { it.url.path })
                    assertEquals(generation + 1, modern.localPublicationGeneration)

                    beforeRequests = requests.size
                    assertEquals(0, modern.importHistory(notListed, onCommittedLocalChange = onCommittedLocalChange))
                    assertNull(modern.failure)
                    assertEquals(HistoryImportResult(mapOf(notListed to HistoryImportOutcome.NOT_LISTED), notListed, false), modern.historyImportResult)
                    assertEquals(listOf("/detail/${notListed.remoteBookId}.html"), requests.drop(beforeRequests).map { it.url.path })
                    assertNull("Confirming adoption cannot invent an absent website chapter", library.progress(notListed))
                    assertNull(library.book(notListed))
                    assertEquals(generation + 1, modern.localPublicationGeneration)

                    // A subsequent hard directory failure must clear the previous successful absence outcome.
                    allHistoryChaptersAbsent = false
                    lastDirectoryStatus = 503
                    beforeRequests = requests.size
                    assertEquals(0, modern.importHistory(notListed, onCommittedLocalChange = onCommittedLocalChange))
                    assertEquals(SourceFailureCodeV1.SERVER_UNAVAILABLE.wireValue, modern.failure)
                    assertNull(modern.historyImportResult)
                    assertEquals(listOf("/detail/${notListed.remoteBookId}.html"), requests.drop(beforeRequests).map { it.url.path })
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(observation, savedObservation())
                    assertEquals(generation + 1, modern.localPublicationGeneration)
                    lastDirectoryStatus = 200
                    return imported
                }
                val imported = verifyMixedRepeatedAndAbsentImports()

                suspend fun verifySelectedHistoryAdoption(): Pair<ReaderLocator, ReaderLocator> {
                    beforeRequests = requests.size
                    val adoptionStarted = Instant.now()
                    assertEquals(1, modern.importHistory(matching, onCommittedLocalChange = onCommittedLocalChange)) // The UI's confirmed per-book adoption.
                    val adoptionFinished = Instant.now()
                    assertNull(modern.failure)
                    assertEquals(HistoryImportResult(mapOf(matching to HistoryImportOutcome.IMPORTED), matching, true), modern.historyImportResult)
                    assertNull(modern.receipt)
                    assertEquals(listOf("/detail/24680.html"), requests.drop(beforeRequests).map { it.url.path })
                    var retained = requireNotNull(library.progress(matching)).locator
                    assertEquals(exact.copy(capturedAt = retained.capturedAt), retained)
                    assertEquals(LocatorPrecision.EXACT, retained.precision)
                    assertFalse(retained.capturedAt.isBefore(adoptionStarted) || retained.capturedAt.isAfter(adoptionFinished))
                    assertEquals(otherChapter, library.progress(changed)?.locator)
                    assertEquals(imported, library.progress(missing)?.locator)
                    assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                    assertNull(library.progress(notListed))
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(observation, savedObservation())

                    beforeRequests = requests.size
                    assertEquals(1, modern.importHistory(changed, onCommittedLocalChange = onCommittedLocalChange))
                    assertNull(modern.failure)
                    assertEquals(HistoryImportResult(mapOf(changed to HistoryImportOutcome.IMPORTED), changed, true), modern.historyImportResult)
                    assertEquals(listOf("/detail/13579.html"), requests.drop(beforeRequests).map { it.url.path })
                    var degraded = requireNotNull(library.progress(changed)).locator
                    assertEquals(DocumentIdentity(changed, "7"), degraded.document)
                    assertEquals(LocatorPrecision.DEGRADED, degraded.precision)
                    assertEquals(0.0, requireNotNull(degraded.chapterProgress), 0.0)
                    assertNull(degraded.blockId)
                    assertNull(degraded.textAnchorDigest)
                    assertNull(degraded.characterOffset)
                    assertNull(degraded.bookProgress)
                    assertEquals(retained, library.progress(matching)?.locator)
                    assertEquals(imported, library.progress(missing)?.locator)
                    assertEquals(generation + 3, modern.localPublicationGeneration)

                    // A concurrent newer local locator makes explicit adoption PRESERVED, not a false success.
                    // Its admitted metadata write still requires Library invalidation even with zero imports.
                    degraded = degraded.copy(capturedAt = Instant.now().plusSeconds(3_600))
                    library.saveProgress(ReadingProgress(changed, degraded))
                    library.saveBook(requireNotNull(library.book(changed)).copy(title = "Retained local metadata"))
                    beforeRequests = requests.size
                    assertEquals(0, modern.importHistory(changed, onCommittedLocalChange = onCommittedLocalChange))
                    assertNull(modern.failure)
                    assertEquals(HistoryImportResult(mapOf(changed to HistoryImportOutcome.PRESERVED), changed, true), modern.historyImportResult)
                    assertEquals(listOf("/detail/${changed.remoteBookId}.html"), requests.drop(beforeRequests).map { it.url.path })
                    assertEquals(degraded, library.progress(changed)?.locator)
                    assertEquals("Controlled ${changed.remoteBookId}", library.book(changed)?.title)
                    assertEquals(retained, library.progress(matching)?.locator)
                    assertEquals(imported, library.progress(missing)?.locator)
                    assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                    assertNull(library.progress(notListed))
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(mountedObservedAt, modern.historyObservedAt)
                    assertEquals(observation, savedObservation())
                    assertEquals(generation + 4, modern.localPublicationGeneration)
                    assertEquals("Metadata-only PRESERVED still notifies Library exactly once", 4, localChangeNotifications)
                    return retained to degraded
                }
                val adoptedLocators = verifySelectedHistoryAdoption()
                var retained = adoptedLocators.first
                val degraded = adoptedLocators.second

                suspend fun verifyHistoryResultRetirementAndCommittedCancellation() {
                    // A successful complete refresh replaces the mounted snapshot and retires its published import result.
                    assertTrue(modern.historyImportResult != null)
                    beforeRequests = requests.size
                    modern.pullHistory()
                    assertNull(modern.failure)
                    assertNull("Previously published outcomes do not belong to the refreshed History snapshot", modern.historyImportResult)
                    assertEquals(listOf("/my/view"), requests.drop(beforeRequests).map { it.url.path })
                    assertEquals(mountedHistory, modern.history)
                    assertEquals(observation.first, savedObservation().first)
                    assertEquals(retained, library.progress(matching)?.locator)
                    assertEquals(degraded, library.progress(changed)?.locator)
                    assertEquals(imported, library.progress(missing)?.locator)
                    assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                    assertNull(library.progress(notListed))
                    assertEquals(generation + 4, modern.localPublicationGeneration)
                    mountedHistory = modern.history.toList()
                    mountedObservedAt = modern.historyObservedAt
                    observation = savedObservation()

                    // Hold the real committed-change callback after Room has committed but before transient UI publication.
                    // Cancelling the original operation here must not lose or duplicate Library invalidation.
                    val committedCompletionEntered = CompletableDeferred<Unit>()
                    val releaseCommittedCompletion = CompletableDeferred<Unit>()
                    val notificationsBeforeCommittedCancellation = localChangeNotifications
                    val locatorBeforeCommittedCancellation = retained
                    beforeRequests = requests.size
                    val committedAdoption = async {
                        modern.importHistory(matching, onCommittedLocalChange = {
                            onCommittedLocalChange()
                            committedCompletionEntered.complete(Unit)
                            releaseCommittedCompletion.await()
                        })
                    }
                    try {
                        withTimeout(5_000) { committedCompletionEntered.await() }
                        val committedLocator = requireNotNull(library.progress(matching)).locator
                        assertTrue("The held completion follows an actual committed progress write",
                            committedLocator.capturedAt.isAfter(locatorBeforeCommittedCancellation.capturedAt))
                        assertEquals(locatorBeforeCommittedCancellation.copy(capturedAt = committedLocator.capturedAt), committedLocator)
                        assertEquals(generation + 5, modern.localPublicationGeneration)
                        assertEquals(notificationsBeforeCommittedCancellation + 1, localChangeNotifications)
                        assertNull("Committed data is not yet a publishable transient History result", modern.historyImportResult)
                        committedAdoption.cancel()
                        releaseCommittedCompletion.complete(Unit)
                        withTimeout(5_000) { committedAdoption.join() }
                        assertTrue(committedAdoption.isCancelled)
                        assertEquals("Cancellation after commit must retain exactly one delivered Library invalidation",
                            notificationsBeforeCommittedCancellation + 1, localChangeNotifications)
                        assertEquals(committedLocator, library.progress(matching)?.locator)
                        assertEquals(generation + 5, modern.localPublicationGeneration)
                        assertNull("The cancelled owner cannot publish a stale adoption result", modern.historyImportResult)
                        assertNull(modern.receipt)
                        assertEquals(degraded, library.progress(changed)?.locator)
                        assertEquals(imported, library.progress(missing)?.locator)
                        assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                        assertNull(library.progress(notListed))
                        assertEquals(mountedHistory, modern.history)
                        assertEquals(mountedObservedAt, modern.historyObservedAt)
                        assertEquals(observation, savedObservation())
                        assertEquals(listOf("/detail/${matching.remoteBookId}.html"), requests.drop(beforeRequests).map { it.url.path })
                        retained = committedLocator
                    } finally {
                        releaseCommittedCompletion.complete(Unit)
                        committedAdoption.cancel()
                    }
                }
                verifyHistoryResultRetirementAndCommittedCancellation()

                suspend fun verifyNativeChapterAndHistoryIsolation() {
                    // Actual signed producer/JNI client: directory authority, exact transport classifier,
                    // fifth parser argument and relative public illustration transport stay one path.
                    // Import directories above evolve their own captured history custody. This independent
                    // chapter/media directory has no import custody, so keep its synthetic session stable.
                    rotateDirectoryCookie = false
                    beforeRequests = requests.size
                    val directory = withContext(Dispatchers.IO) { client.directory(missing.remoteBookId) }
                    assertEquals(missing, directory.bookIdentity)
                    modern.recordNativeDirectory(directory)
                    val chapter = directory.chapters.single { it.chapterId == "4" }
                    assertEquals(publishedChapterUrl, chapter.url)
                    val observedChapter = modern.history.single { it.summary.identity == missing }.chapter
                    assertTrue(client.matchesHistoryChapter(missing.remoteBookId, observedChapter, chapter))
                    assertFalse("A different canonical URL is not proved by a coincident chapter ID",
                        client.matchesHistoryChapter(missing.remoteBookId, observedChapter.copy(canonicalUrl = unlistedChapterUrl), chapter))
                    assertEquals(listOf("/detail/${missing.remoteBookId}.html"), requests.drop(beforeRequests).map { it.url.path })

                    chapterResponse = 403 to """<!doctype html><html><body><div class="cf-chl-widget">Controlled verification challenge</div></body></html>"""
                    beforeRequests = requests.size
                    var returnedDocument: ReaderDocument? = null
                    val challenge = runCatching {
                        returnedDocument = withContext(Dispatchers.IO) { client.chapter(chapter, missing.remoteBookId) }
                    }.exceptionOrNull() as? SourceProjectionException
                    assertEquals(SourceFailureCodeV1.VERIFICATION_REQUIRED, challenge?.code)
                    assertNull("A complete 403 challenge must not publish a document", returnedDocument)
                    val verification = requireNotNull(challenge?.readVerification)
                    assertEquals(publishedChapterUrl, verification.requestUrl(sourceId, installed.packageSha256, installed.effectiveGrantFingerprint))
                    assertFalse("An unadmitted parent cannot replace the exact failed target",
                        withContext(Dispatchers.IO) { client.classifyReadVerification(verification, chapterPage, unlistedChapterUrl) })
                    assertTrue(withContext(Dispatchers.IO) { client.classifyReadVerification(verification, chapterPage, publishedChapterUrl) })
                    assertEquals("Challenge classification cannot retry transport", listOf(publishedChapterUrl),
                        requests.drop(beforeRequests).map { it.url.toString() })
                    assertEquals(imported, library.progress(missing)?.locator)

                    chapterResponse = 200 to chapterPage
                    beforeRequests = requests.size
                    val document = withContext(Dispatchers.IO) { client.chapter(chapter, missing.remoteBookId) }
                    assertTrue("A versioned response must still belong to the original book and chapter",
                        document.identity.namesSameDocumentAs(DocumentIdentity(missing, "4")))
                    assertEquals("Chapter 4", document.title)
                    assertEquals("Original controlled chapter body.", document.blocks.filterIsInstance<ReaderBlock.Paragraph>().single().text)
                    val image = document.blocks.filterIsInstance<ReaderBlock.Image>().single()
                    val resource = image.resource as ReaderResourceRef.RemoteHttps
                    assertEquals(ReaderResourceRef.RemoteHttps(illustrationUrl, MediaPurpose.PUBLIC), resource)
                    val mediaLease = modern.sourceReadLease(installed)
                    val illustration = withContext(Dispatchers.IO) {
                        gateway.fetchPublicMedia(SourceGatewayFactory.networkGrant(installed), resource.url) { mediaLease.admit() }
                    }
                    assertEquals("image/png", illustration.contentType)
                    assertTrue(illustrationBytes.contentEquals(illustration.bytes))
                    assertEquals(listOf(publishedChapterUrl, illustrationUrl), requests.drop(beforeRequests).map { it.url.toString() })
                    assertNull(library.book(BookIdentity.Remote(sourceId, "86420")))
                    assertNull(library.book(BookIdentity.Remote(sourceId, "75310")))

                    for ((status, body, expected) in listOf(
                        Triple(401, """<!doctype html><html><body><form id="login"><input name="email"><input name="password"></form></body></html>""", SourceErrorCode.SESSION_REQUIRED),
                        Triple(429, """<!doctype html><html><body>Too many requests</body></html>""", SourceErrorCode.RATE_LIMITED),
                    )) {
                        chapterResponse = status to body
                        beforeRequests = requests.size
                        returnedDocument = null
                        val failure = runCatching {
                            returnedDocument = withContext(Dispatchers.IO) { client.chapter(chapter, missing.remoteBookId) }
                        }.exceptionOrNull()
                        assertEquals("HTTP $status must retain the producer's typed failure", expected, (failure as? SourceException)?.code)
                        assertNull("HTTP $status cannot publish a document", returnedDocument)
                        assertEquals(listOf(publishedChapterUrl), requests.drop(beforeRequests).map { it.url.toString() })
                        assertEquals(imported, library.progress(missing)?.locator)
                    }
                    // The real producer recognizes this as content; non2xx admission must still stop parse/publication.
                    for ((status, expected) in listOf(503 to SourceFailureCodeV1.SERVER_UNAVAILABLE, 403 to SourceFailureCodeV1.ACCESS_DENIED)) {
                        chapterResponse = status to chapterPage
                        beforeRequests = requests.size
                        returnedDocument = null
                        val failure = runCatching {
                            returnedDocument = withContext(Dispatchers.IO) { client.chapter(chapter, missing.remoteBookId) }
                        }.exceptionOrNull() as? SourceProjectionException
                        assertEquals(expected, failure?.code)
                        assertNull("Misclassified HTTP $status cannot publish a document", returnedDocument)
                        assertNull(failure?.readVerification)
                        assertEquals(listOf(publishedChapterUrl), requests.drop(beforeRequests).map { it.url.toString() })
                        assertEquals(imported, library.progress(missing)?.locator)
                    }
                    assertEquals(retained, library.progress(matching)?.locator)
                    assertEquals(degraded, library.progress(changed)?.locator)
                    assertEquals(generation + 5, modern.localPublicationGeneration)

                    anonymous = true
                    beforeRequests = requests.size
                    modern.checkAccount()
                    assertNull(modern.failure)
                    assertFalse(modern.authenticated)
                    assertEquals("anonymous", modern.accountState)
                    assertTrue(modern.history.isEmpty())
                    assertNull(modern.historyObservedAt)
                    assertEquals(listOf("/my/view"), requests.drop(beforeRequests).map { it.url.path })
                    beforeRequests = requests.size
                    assertEquals(0, modern.importHistory(changed, onCommittedLocalChange = onCommittedLocalChange))
                    assertEquals(SourceFailureCodeV1.INCOMPLETE.wireValue, modern.failure)
                    assertNull("A retired snapshot cannot publish import outcomes", modern.historyImportResult)
                    assertEquals("Saved History cannot revive anonymous account authority", beforeRequests, requests.size)
                    assertEquals(degraded, library.progress(changed)?.locator)
                    assertEquals(generation + 5, modern.localPublicationGeneration)
                    assertEquals(5, localChangeNotifications)
                    assertEquals("Import and adoption never rewrite undated website observations", observation, savedObservation())
                    val continueReading = library.readerHistoryEntries()
                    assertEquals(websiteChapters.keys - notListed, continueReading.map { it.book.identity }.toSet())
                    assertTrue(continueReading.none { it.localMembership || it.readLater })
                    assertEquals(imported, continueReading.single { it.book.identity == missing }.progress?.locator)
                    assertEquals(historyOnlyBefore, library.readerHistoryEntry(historyOnly))
                    assertNull(library.progress(historyOnly))
                    assertNull(library.book(notListed))
                    assertNull(library.progress(notListed))
                    assertTrue(library.libraryEntries().isEmpty())
                    assertTrue(library.readLaterEntries().isEmpty())
                    assertTrue(library.collections().isEmpty())
                    assertTrue("History cannot create mirror roots", library.remoteMirrorSourceRoots().isEmpty())
                    assertNull("History cannot infer membership", library.remoteMirrorSnapshot(sourceId, historyOwner))
                    database.openHelper.readableDatabase.query(
                        "SELECT COUNT(*) FROM protected_source_observations WHERE source_id = ? AND durable_owner = ? AND kind = 'favorites'",
                        arrayOf(sourceId, historyOwner),
                    ).use { cursor ->
                        check(cursor.moveToFirst())
                        assertEquals("History cannot publish a website favorites snapshot", 0L, cursor.getLong(0))
                    }
                    assertTrue(requests.all { it.method == NetworkMethod.GET && (it.url.path == "/my/view" ||
                        it.url.path in allDirectoryPaths || it.url.toString() in setOf(publishedChapterUrl, illustrationUrl)) })

                    // History directory isolation + persisted proof rejection + concurrent token non-aliasing.
                    val matchingDir = org.tsuyomi.shared.sourcecontract.SourceDirectory(
                        matching,
                        listOf(org.tsuyomi.shared.sourcecontract.SourceChapter("2", "Chapter 2", "https://www.esjzone.one/forum/${matching.remoteBookId}/2.html")),
                        complete = true,
                    )
                    val matchingLease = modern.sourceReadLease(installed)
                    val historyMatching = withContext(Dispatchers.IO) { client.historyDirectory(matching.remoteBookId) }
                    assertEquals(matching, historyMatching.directory.bookIdentity)
                    assertFalse("historyDirectory must not populate normal reading directoryEvidence", client.hasDirectoryEvidence(matching.remoteBookId))
                    assertTrue(client.hasDirectoryEvidence(missing.remoteBookId))

                    // Concurrent nativeReadLease calls for the same book remain isolated per withNativeDirectoryRequest token.
                    kotlinx.coroutines.coroutineScope {
                        val leaseA = async {
                            modern.withNativeDirectoryRequest(missing) {
                                modern.nativeReadLease(
                                    installed,
                                    org.tsuyomi.source.extensionmanager.SourcePolicyNativeReadOperation.DIRECTORY,
                                    missing.remoteBookId,
                                    null,
                                )
                                kotlinx.coroutines.yield()
                                modern.recordNativeDirectory(org.tsuyomi.shared.sourcecontract.SourceDirectory(missing, listOf(chapter), complete = true))
                            }
                        }
                        val leaseB = async {
                            modern.withNativeDirectoryRequest(missing) {
                                modern.nativeReadLease(
                                    installed,
                                    org.tsuyomi.source.extensionmanager.SourcePolicyNativeReadOperation.DIRECTORY,
                                    missing.remoteBookId,
                                    null,
                                )
                                modern.recordNativeDirectory(org.tsuyomi.shared.sourcecontract.SourceDirectory(missing, listOf(chapter), complete = true))
                            }
                        }
                        val historyConcurrent = async(Dispatchers.IO) { client.historyDirectory(missing.remoteBookId) }
                        leaseA.await()
                        leaseB.await()
                        assertEquals(missing, historyConcurrent.await().directory.bookIdentity)
                    }

                    // A persisted directory proof restored for reading cannot authorize History matching or absence.
                    assertTrue(client.restoreDirectoryEvidence(matching.remoteBookId, matchingDir, matchingLease) { })
                    val matchingObserved = modern.history.firstOrNull()?.chapter
                        ?: org.tsuyomi.source.extensionmanager.SourceHistoryChapterV1("2", "Chapter 2", "https://www.esjzone.one/forum/${matching.remoteBookId}/2.html")
                    val persistedMatchFailure = runCatching {
                        client.matchesHistoryChapter(matching.remoteBookId, matchingObserved.copy(chapterId = "2"), matchingDir.chapters.single())
                    }.exceptionOrNull() as? SourceProjectionException
                    assertEquals(SourceFailureCodeV1.INCOMPLETE, persistedMatchFailure?.code)
                    val persistedAbsenceFailure = runCatching {
                        client.admitHistoryChapterAbsence(matching.remoteBookId, matchingObserved.copy(chapterId = "999"), matchingDir)
                    }.exceptionOrNull() as? SourceProjectionException
                    assertEquals(SourceFailureCodeV1.INCOMPLETE, persistedAbsenceFailure?.code)
                }
                verifyNativeChapterAndHistoryIsolation()
            } finally { flow.close() }
        }
    }

    @Test
    fun credentialBoundEsjRecordlessTargetRecoveryStopsBeforeContinuationAndCrossesEmptyPages() = runBlocking {
        val installed = installCredentialBoundEsjFixture()
        withContext(Dispatchers.Main.immediate) {
            val sourceId = installed.manifest.sourceId.value
            assertEquals("org.tsuyomi.esjzone", sourceId)
            assertEquals("credential-bound", installed.sourcePolicy?.favorites?.writeIdentity?.mode)
            VerifiedBrowserSessionStore(context).put(SourceCredentialPartition(sourceId, HttpsOrigin("https://www.esjzone.one")),
                VerifiedBrowserSession("fixture_session=target-account", "fixture-webview-agent/1",
                    cookieInfo = listOf("fixture_session=target-account; Domain=www.esjzone.one; Path=/; Secure; HttpOnly")))
            val account = """<nav class="navbar"><a class="dropdown-toggle" href="/my/view">ControlledTarget<span>3104 EXP</span></a></nav>"""
            fun page(number: Int, books: List<String>, next: Int?): String {
                val rows = if (books.isEmpty()) "<tr><td>沒有收藏</td></tr>" else books.joinToString("") { book ->
                    """<tr><td><div class="product-info"><div class="product-title"><a href="/detail/$book.html">Controlled $book</a></div></div></td></tr>"""
                }
                val continuation = if (next == null) """<li class="disabled"><span>下一頁</span></li>"""
                    else """<li><a href="/my/favorite/udate/$next" rel="next">下一頁</a></li>"""
                return """$account<div class="table-responsive"><table><thead><tr><th>收藏作品</th></tr></thead><tbody>$rows</tbody></table></div><ul class="pagination"><li class="active"><a href="/my/favorite/udate/$number">$number</a></li>$continuation</ul>"""
            }
            var pages = listOf(page(1, listOf("97531"), null))
            val requests = CopyOnWriteArrayList<HostHttpRequest>()
            suspend fun respond(request: HostHttpRequest): HostHttpResponse {
                requests += request
                assertEquals(NetworkMethod.GET, request.method)
                assertEquals("www.esjzone.one", request.url.host)
                assertNull(request.url.rawQuery)
                val path = request.url.path
                val content = if (path == "/my/view") account else {
                    val number = path.removePrefix("/my/favorite/udate/").toIntOrNull()
                    check(number != null && number in 1..pages.size) { "Recovery read beyond its observed target: $path" }
                    pages[number - 1]
                }
                val html = """<!doctype html><html><head><link rel="canonical" href="https://www.esjzone.one$path"></head><body>$content</body></html>"""
                return HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8"), html.toByteArray())
            }
            val wire = object : HostHttpTransport, HostNativeSingleHandoffTransport {
                override suspend fun execute(request: HostHttpRequest) = respond(request)
                override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
                    requireNotNull(request.nativeAcceptance).invoke()
                    return respond(request)
                }
            }
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("Target recovery cannot open a legacy browser") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            fun book(id: String) = summary(sourceId, id, "Controlled $id").copy(canonicalUrl = "https://www.esjzone.one/detail/$id.html")
            suspend fun seed(id: String): String {
                val summary = book(id)
                val record = library.beginRemoteMutation(org.tsuyomi.core.database.RemoteMutationRequest(
                    LibraryBook(summary.identity, summary.title, SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME, canonicalUrl = summary.canonicalUrl),
                    operation = "ADD", packageDigest = installed.packageSha256, packageVersion = installed.manifest.version.original,
                    capabilitySetFingerprint = requireNotNull(installed.effectiveGrantFingerprint),
                    registryGeneration = requireNotNull(library.sourceAvailability(sourceId)).generation, startedAt = SOURCE_FLOW_TEST_TIME,
                    pinLocalBook = false, credentialAuthority = SourceGatewayFactory.searchCredentialAuthority(context, installed),
                    credentialStorageRevision = SourceGatewayFactory.credentialStorageRevision(context, installed), accountId = null,
                    writeIdentityMode = "credential-bound", durableOwner = SourceGatewayFactory.durableOwner(context, installed)))
                assertTrue(library.transitionRemoteMutation(record, RemoteReconciliationState.PENDING_USER_ACTION,
                    RemoteReconciliationState.IN_FLIGHT, SOURCE_FLOW_TEST_TIME))
                assertTrue(library.transitionRemoteMutation(record, RemoteReconciliationState.IN_FLIGHT,
                    RemoteReconciliationState.UNRESOLVED, SOURCE_FLOW_TEST_TIME))
                return record
            }
            try {
                flow.open(installed)
                flow.modern.pullFavorites()
                assertNull(flow.modern.failure)
                val mirror = requireNotNull(flow.modern.libraryMirrorSnapshot(sourceId))
                val visible = flow.modern.favorites.toList()
                assertEquals(listOf("97531"), visible.map { it.identity.remoteBookId })
                val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
                val unrelated = seed("86420")
                for (targetPage in listOf(1, 2)) {
                    val target = if (targetPage == 1) "24680" else "13579"
                    val record = seed(target)
                    pages = if (targetPage == 1) listOf(page(1, listOf(target), 2))
                        else listOf(page(1, emptyList(), 2), page(2, listOf(target), 3))
                    val start = requests.size
                    assertEquals(RemoteMutationUiResult.CurrentStateObserved, flow.modern.reconcileFavorite(book(target), policy))
                    assertNull(flow.modern.failure)
                    assertEquals((1..targetPage).map { "/my/favorite/udate/$it" }, requests.drop(start).map { it.url.path })
                    assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(record))
                    assertEquals("UNRESOLVED", reconciliationState(unrelated))
                    assertEquals(mirror, flow.modern.libraryMirrorSnapshot(sourceId))
                    assertEquals(visible, flow.modern.favorites)
                }
                assertTrue(library.libraryEntries().isEmpty())
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally { flow.close() }
        }
    }

    @Test
    fun productionDetailFavoriteRecoveryKeepsUnknownMembershipAndDropsAbandonedProcessState() {
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        fun openFavoriteRefresh(inMenu: Boolean = false) {
            composeRule.onNodeWithContentDescription(if (inMenu) "更多加入选项" else "更多操作").performClick()
            if (inMenu && fixtureInstaller.activePackage?.publisherIdentity is org.tsuyomi.source.extensionmanager.HxpPublisherIdentity.Signed) {
                composeRule.onNodeWithTag("detail-apply-website-destination").assertIsSelected()
            }
            composeRule.onNodeWithText(context.getString(R.string.detail_website_favorites_refresh)).performClick()
        }
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        val sourceId = "org.tsuyomi.esjzone"
        val book = summary(sourceId, "24680", "Controlled favorite").copy(canonicalUrl = "https://www.esjzone.one/detail/24680.html")
        val initialCookie = "fixture_session=detail-account"
        val expectedCookie = AtomicReference(initialCookie)
        val retireOnDetail = AtomicBoolean(false)
        val challengeFavorites = AtomicBoolean(false)
        val anonymousAccount = AtomicBoolean(false)
        val holdPublication = AtomicBoolean(false)
        val publicationEntered = CompletableDeferred<Unit>()
        val publicationRelease = CompletableDeferred<Unit>()
        val holdReplacementFavorites = AtomicBoolean(false)
        val replacementFavoriteEntered = CompletableDeferred<Unit>()
        val replacementFavoriteRelease = CompletableDeferred<Unit>()
        val holdFavorites = AtomicBoolean(false)
        val heldFavoriteEntered = CompletableDeferred<Unit>()
        val heldFavoriteRelease = CompletableDeferred<Unit>()
        val requests = CopyOnWriteArrayList<HostHttpRequest>()
        val account = """<nav class="navbar"><a class="dropdown-toggle" href="/my/view">ControlledDetail<span>3104 EXP</span></a></nav>"""
        val anonymousContent = """<nav class="navbar"><a href="/login">登入</a></nav><form action="/login" method="post"><input name="email" type="email"><input name="password" type="password"></form>"""
        val favoritesContent = """$account<div class="table-responsive"><table><tbody><tr><td><div class="product-info"><div class="product-title"><a href="/detail/24680.html">Controlled favorite</a></div></div></td></tr></tbody></table></div><ul class="pagination"><li class="active"><a href="/my/favorite/udate/1">1</a></li><li class="disabled"><span>下一頁</span></li></ul>"""
        fun pageHtml(path: String, content: String): String =
            """<!doctype html><html><head><link rel="canonical" href="https://www.esjzone.one$path"></head><body>$content</body></html>"""
        suspend fun respond(request: HostHttpRequest): HostHttpResponse {
            requests += request
            require(request.method == NetworkMethod.GET && request.url.host == "www.esjzone.one" && request.url.rawQuery == null)
            assertEquals(expectedCookie.get(), request.headers["cookie"])
            val path = request.url.path
            val content = when (path) {
                "/my/view" -> if (anonymousAccount.get()) anonymousContent else account
                "/my/favorite/udate/1" -> {
                    if (holdReplacementFavorites.compareAndSet(true, false)) {
                        replacementFavoriteEntered.complete(Unit)
                        replacementFavoriteRelease.await()
                    }
                    if (holdFavorites.compareAndSet(true, false)) {
                        heldFavoriteEntered.complete(Unit)
                        heldFavoriteRelease.await()
                    }
                    // Page 1 alone is not exhaustion proof; match the producer's explicit disabled-next terminal case.
                    if (anonymousAccount.get()) anonymousContent
                    else if (challengeFavorites.compareAndSet(true, false)) "<div>安全驗證</div>" else favoritesContent
                }
                "/detail/24680.html" -> """<div class="container"><h2>Controlled favorite</h2><ul class="book-detail"><li><label>狀態：</label>連載</li></ul><div class="description"><p>Controlled description</p></div><div id="chapterList"><a href="/forum/24680/91.html">Chapter 91</a></div></div>"""
                else -> error("Unexpected controlled Detail recovery request")
            }
            val headers = if (path == "/detail/24680.html" && retireOnDetail.compareAndSet(true, false)) {
                val cookie = expectedCookie.get() + "-rotated"
                expectedCookie.set(cookie)
                HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8", "Set-Cookie" to "$cookie; Path=/; Secure; HttpOnly")
            } else HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8")
            val html = pageHtml(path, content)
            return HostHttpResponse(200, request.url, headers, html.toByteArray(Charsets.UTF_8))
        }
        val wire = object : HostHttpTransport, HostNativeSingleHandoffTransport {
            override suspend fun execute(request: HostHttpRequest) = respond(request)
            override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
                requireNotNull(request.nativeAcceptance).invoke()
                return respond(request)
            }
        }
        fun newFlow(): SourceFlowController {
            lateinit var current: SourceFlowController
            current = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> current.modern.nativeReadLease(pkg, operation, identity, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("Native recovery must not invoke the legacy browser loader") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            return current
        }
        val application = context.applicationContext as TsuyomiApplication
        val models = ViewModelStore()
        var navigationModels = ViewModelStore()
        val covers = SourceCoverCache(context)
        val navReference = AtomicReference<NavHostController>()
        val routeReference = AtomicReference<SourceRouteOwner>()
        val detailReference = AtomicReference<SourceDetailRouteOwner>()
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val restoration = StateRestorationTester(composeRule)
        lateinit var installed: org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
        var flow = newFlow()
        var abandonedFlow: SourceFlowController? = null
        lateinit var libraryFlow: LibraryFlowController
        lateinit var localBook: LocalBookFlow
        lateinit var imports: PublicationImportCoordinator
        lateinit var durableActor: String
        lateinit var retiredOwner: () -> Boolean
        fun waitForRecoveryGate(label: String, gate: CompletableDeferred<Unit>) {
            try {
                // UI-owned continuations need Compose's scheduler, not a blocking instrumentation-thread await.
                composeRule.waitUntil(5_000) { gate.isCompleted }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError(
                    "Timed out waiting for $label; publicationEntered=${publicationEntered.isCompleted}, " +
                        "replacementFavoriteEntered=${replacementFavoriteEntered.isCompleted}, heldFavoriteEntered=${heldFavoriteEntered.isCompleted}, " +
                        "publicationArmed=${holdPublication.get()}, working=${flow.modern.working}, hasFailure=${flow.modern.failure != null}, " +
                        "pending=${navReference.get()?.currentBackStackEntry?.savedStateHandle?.get<Boolean>(DetailFavoriteReadPendingKey) == true}, " +
                        "accountRequests=${requests.count { it.url.path == "/my/view" }}, " +
                        "favoriteRequests=${requests.count { it.url.path == "/my/favorite/udate/1" }}",
                    timeout,
                )
            }
        }
        try {
            main {
                installed = installCredentialBoundEsjFixture()
                fixtureInstaller.restoreInstalled()
                assertEquals("credential-bound", installed.sourcePolicy?.favorites?.writeIdentity?.mode)
                VerifiedBrowserSessionStore(context).put(SourceCredentialPartition(sourceId, HttpsOrigin("https://www.esjzone.one")),
                    VerifiedBrowserSession(initialCookie, "fixture-webview-agent/1",
                        cookieInfo = listOf("$initialCookie; Domain=www.esjzone.one; Path=/; Secure; HttpOnly")))
                assertNull(flow.selectedBook)
                flow.open(installed)
                flow.prepareBook(book)
                assertNull(flow.modern.favoritePresence(installed, book.identity))
                flow.modern.pullFavorites()
                assertNull(flow.modern.failure)
                durableActor = SourceGatewayFactory.durableOwner(context, installed)
                assertEquals(listOf(book.identity), requireNotNull(flow.remoteMirrorSnapshot(installed)).books.map { it.book.identity })
                assertEquals(true, flow.modern.favoritePresence(installed, book.identity))
                assertEquals(false, flow.modern.favoritePresence(installed, BookIdentity.Remote(sourceId, "24681")))
                retiredOwner = flow.modern.favoriteSnapshotOwner()
                assertTrue(retiredOwner())
                libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
                localBook = LocalBookFlow(application, SavedStateHandle()).also { models.put("favorite-recovery-local", it) }
                imports = PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("favorite-recovery-imports", it) }
                retireOnDetail.set(true)
            }
            restoration.setContent {
                if (mounted.value) DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    val current = flow
                    val nav = rememberNavController()
                    navReference.set(nav)
                    val routes = remember(nav, current) { SourceRouteOwner(fixtureInstaller, current, covers, nav, {}, library, {
                        if (holdPublication.compareAndSet(true, false)) {
                            publicationEntered.complete(Unit)
                            publicationRelease.await()
                        }
                    }) }
                    routeReference.set(routes)
                    val navigationModelOwner = remember(navigationModels) {
                        object : androidx.lifecycle.ViewModelStoreOwner { override val viewModelStore = navigationModels }
                    }
                    CompositionLocalProvider(
                        androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner provides navigationModelOwner,
                        LocalDestinationScaffold provides DestinationScaffold(
                            TsuyomiWindowSize(400, 800), topBar = { _, _ -> }, navigation = { _, _, _ -> },
                        ),
                    ) {
                        NavHost(nav, startDestination = Routes.Detail,
                            enterTransition = { androidx.compose.animation.EnterTransition.None }, exitTransition = { androidx.compose.animation.ExitTransition.None },
                            popEnterTransition = { androidx.compose.animation.EnterTransition.None }, popExitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            detailRoute(nav, routes, libraryFlow, { detail, _, _, _, refresh ->
                                detailReference.set(detail)
                                org.tsuyomi.feature.book.BookDetailTopBar("书籍详情", false, {}, {}, {}, {},
                                    cacheAvailable = false, directoryAvailable = false, refreshWebsiteFavorites = refresh)
                            }, {}, localBook, imports)
                            // Observe the production navigation boundary without creating a real-network WebView.
                            // Browser rendering/saving and signed-source write readiness remain separate parent proofs.
                            composable(Routes.Verification) { }
                        }
                    }
                } }
            }
            composeRule.waitUntil(10_000) {
                detailReference.get()?.state is SourceBookState.Content && detailReference.get()?.directoryState is SourceBookState.Content
            }
            composeRule.onNodeWithText(context.getString(R.string.detail_website_favorites_status)).assertDoesNotExist()
            main {
                assertTrue(flow.modern.authenticated)
                assertTrue(flow.modern.canPublishSourceResult(sourceId))
                assertEquals("Native cookie rotation keeps the same durable actor", durableActor,
                    SourceGatewayFactory.durableOwner(context, installed))
                assertEquals("The saved actor's shelf remains visible after native cookie rotation",
                    listOf(book.identity), requireNotNull(flow.remoteMirrorSnapshot(installed)).books.map { it.book.identity })
                assertFalse("Passive display must not revive the old native COPY proof", flow.modern.canCopyFavoriteShelf())
                assertEquals("Detail can still display this actor's previously persisted membership", true,
                    flow.modern.favoritePresence(installed, book.identity))
                assertEquals(true, navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(RemoteBookMembershipKey))
                assertFalse("Retained membership must not revive the old mirror owner", retiredOwner())
                assertEquals("Public metadata must not implicitly read private favorites", 1, requests.count { it.url.path == "/my/favorite/udate/1" })
            }
            val metadataReads = requests.count { it.url.path == "/detail/24680.html" }
            openFavoriteRefresh(inMenu = true)
            // Settle this recovery's notification tail before arming the next callback suspension.
            composeRule.waitUntil(10_000) { !flow.modern.working &&
                requests.count { it.url.path == "/my/favorite/udate/1" } > 1 &&
                navReference.get().currentBackStackEntry?.savedStateHandle?.get<Boolean>(RemoteBookMembershipKey) == true &&
                navReference.get().currentBackStackEntry?.savedStateHandle?.get<Boolean>(DetailFavoriteReadPendingKey) != true }
            composeRule.onNodeWithText(context.getString(R.string.detail_website_favorites_status)).assertDoesNotExist()
            main {
                assertEquals("Explicit refresh must issue a new protected read despite retained status", 2,
                    requests.count { it.url.path == "/my/favorite/udate/1" })
                assertEquals(true, navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(RemoteBookMembershipKey))
                assertEquals(listOf(book.identity), requireNotNull(flow.remoteMirrorSnapshot(installed)).books.map { it.book.identity })
                assertFalse("Fresh recovery cannot revive the retired owner", retiredOwner())
                assertEquals(metadataReads, requests.count { it.url.path == "/detail/24680.html" })
                retireOnDetail.set(true)
                detailReference.get().execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name)
                holdPublication.set(true)
            }
            openFavoriteRefresh()
            waitForRecoveryGate("older post-read publication callback", publicationEntered)
            main {
                publicationEntered.await()
                assertFalse("The older explicit recovery is suspended after its protected read", flow.modern.working)
                assertEquals(true, navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey))
                retireOnDetail.set(true)
                detailReference.get().execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name)
                holdReplacementFavorites.set(true)
            }
            val metadataBeforeReplacement = requests.count { it.url.path == "/detail/24680.html" }
            openFavoriteRefresh()
            waitForRecoveryGate("replacement favorites physical endpoint", replacementFavoriteEntered)
            main {
                replacementFavoriteEntered.await()
                assertTrue(flow.modern.working)
                assertTrue(detailReference.get().favoriteReadRecoveryIsCurrent(installed, navReference.get().currentBackStackEntry!!.id, false))
            }
            // Complete the older real post-read notification while the replacement private read is still suspended.
            composeRule.runOnIdle { publicationRelease.complete(Unit) }
            composeRule.waitForIdle()
            main {
                assertTrue("Older cleanup must not settle the newer recovery", flow.modern.working)
                assertTrue(detailReference.get().favoriteReadRecoveryIsCurrent(installed, navReference.get().currentBackStackEntry!!.id, false))
                assertEquals(true, navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey))
                assertEquals("Older settlement cannot replay public metadata", metadataBeforeReplacement,
                    requests.count { it.url.path == "/detail/24680.html" })
                replacementFavoriteRelease.complete(Unit)
            }
            composeRule.waitUntil(10_000) { !flow.modern.working &&
                navReference.get().currentBackStackEntry?.savedStateHandle?.get<Boolean>(RemoteBookMembershipKey) == true &&
                navReference.get().currentBackStackEntry?.savedStateHandle?.get<Boolean>(DetailFavoriteReadPendingKey) != true }
            main {
                assertEquals("Replacement recovery must finish without replaying metadata", metadataBeforeReplacement,
                    requests.count { it.url.path == "/detail/24680.html" })
                retireOnDetail.set(true)
                detailReference.get().execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name)
                challengeFavorites.set(true)
            }
            openFavoriteRefresh()
            composeRule.waitUntil(10_000) { navReference.get().currentDestination?.route == Routes.Verification &&
                navReference.get().currentBackStackEntry?.lifecycle?.currentState == androidx.lifecycle.Lifecycle.State.RESUMED }
            val metadataBeforeRenewal = requests.count { it.url.path == "/detail/24680.html" }
            val favoritesBeforeRenewal = requests.count { it.url.path == "/my/favorite/udate/1" }
            main {
                val nav = navReference.get()
                val routes = routeReference.get()
                val verification = nav.currentBackStackEntry!!
                val origin = requireNotNull(nav.previousBackStackEntry)
                assertEquals("https://www.esjzone.one/my/favorite/udate/1", routes.nativeReadVerificationUrl(verification.id))
                assertTrue(routes.nativeReadVerification(verification.id)!!.automaticRenewal)
                assertEquals(true, nav.previousBackStackEntry!!.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey))
                // Classify the exact shared controlled response through the real owner/SDK before completing.
                // This supplies the native renewal prerequisite, not live WebView capture/session-save evidence.
                val renewalUrl = requireNotNull(routes.nativeReadVerificationUrl(verification.id))
                assertTrue("The signed producer must classify the exact controlled favorites page before renewal",
                    routes.classifyNativeReadRenewal(verification.id, org.tsuyomi.core.webview.CapturedVerifiedPage(
                        renewalUrl, renewalUrl, pageHtml("/my/favorite/udate/1", favoritesContent))))
                expectedCookie.set(initialCookie)
                var predicateAdmission: Boolean? = null
                assertTrue(routes.completeVerification(verification.id, current = {
                    routes.nativeReadVerificationIsCurrent(verification.id).also { predicateAdmission = it }
                }, saveSession = {}))
                assertEquals("Verification predicate admission must be evaluated and true; null means not invoked", true, predicateAdmission)
                assertEquals("Verification completion must return to its captured origin", origin.id, nav.currentBackStackEntry?.id)
                assertEquals("The captured renewal origin must return as Detail", Routes.Detail, nav.currentDestination?.route)
                val handoff = routes.hasNativeReadRenewalRetry(origin.id, installed)
                val recoveryCurrent = detailReference.get().favoriteReadRecoveryIsCurrent(installed, origin.id,
                    routes.hasCurrentNativeReadRecoveryFrom(origin.id, installed))
                val pending = origin.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey)
                val membership = origin.savedStateHandle.get<Boolean>(RemoteBookMembershipKey)
                val settled = !flow.modern.working && membership == true && flow.modern.favoriteSnapshotOwner()() &&
                    requests.count { it.url.path == "/my/favorite/udate/1" } > favoritesBeforeRenewal
                assertTrue("Returned favorites renewal needs an admitted handoff, current recovery or fresh settlement; " +
                    "handoff=$handoff, recoveryCurrent=$recoveryCurrent, pending=$pending, membership=$membership, settled=$settled",
                    handoff || recoveryCurrent || settled)
                assertTrue("Returned favorites renewal must retain pending ownership until fresh settlement; " +
                    "pending=$pending, membership=$membership, settled=$settled", pending == true || settled)
            }
            composeRule.waitUntil(10_000) {
                navReference.get().currentDestination?.route == Routes.Detail && !flow.modern.working &&
                    requests.count { it.url.path == "/my/favorite/udate/1" } > favoritesBeforeRenewal &&
                    navReference.get().currentBackStackEntry?.savedStateHandle?.get<Boolean>(RemoteBookMembershipKey) == true &&
                    navReference.get().currentBackStackEntry?.savedStateHandle?.get<Boolean>(DetailFavoriteReadPendingKey) != true
            }
            composeRule.onNodeWithText(context.getString(R.string.detail_website_favorites_status)).assertDoesNotExist()
            main {
                assertEquals("The admitted continuation must perform exactly one fresh protected read", favoritesBeforeRenewal + 1,
                    requests.count { it.url.path == "/my/favorite/udate/1" })
                assertTrue("Retained Detail status alone does not prove a successful renewal", flow.modern.favoriteSnapshotOwner()())
                assertEquals(true, navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(RemoteBookMembershipKey))
                assertEquals("Valid favorites verification return must not replay metadata", metadataBeforeRenewal,
                    requests.count { it.url.path == "/detail/24680.html" })
                assertNull(navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey))
                retireOnDetail.set(true)
                detailReference.get().execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name)
                challengeFavorites.set(true)
            }
            openFavoriteRefresh()
            // The source's automatic-renewal cooldown leaves the second recovery explicitly user-controlled.
            composeRule.waitUntil(10_000) { !flow.modern.working && flow.modern.readVerification("favorites", navReference.get().currentBackStackEntry!!.id) != null }
            main {
                val ownerId = navReference.get().currentBackStackEntry!!.id
                val recovery = requireNotNull(flow.modern.readVerification("favorites", ownerId))
                val failure = flow.modern.failure
                val receipt = flow.modern.receipt
                val blocked = flow.modern.verificationNavigationBlocked
                val requestsBeforeSnapshot = requests.size
                flow.modern.libraryMirrorSnapshot(sourceId)
                assertTrue("A passive Library read must preserve the exact paused foreground recovery",
                    flow.modern.readVerification("favorites", ownerId) === recovery)
                assertTrue(flow.modern.ownsReadFailure("favorites", ownerId))
                assertEquals(failure, flow.modern.failure)
                assertEquals(receipt, flow.modern.receipt)
                assertEquals(blocked, flow.modern.verificationNavigationBlocked)
                assertFalse(flow.modern.cookieMetadataPromptVisible)
                assertEquals(requestsBeforeSnapshot, requests.size)
            }
            composeRule.onNodeWithText(context.getString(R.string.title_verification)).performClick()
            composeRule.waitUntil(10_000) { navReference.get().currentDestination?.route == Routes.Verification &&
                navReference.get().currentBackStackEntry?.lifecycle?.currentState == androidx.lifecycle.Lifecycle.State.RESUMED }
            val metadataBeforeCancel = requests.count { it.url.path == "/detail/24680.html" }
            main {
                val nav = navReference.get()
                val routes = routeReference.get()
                assertEquals("https://www.esjzone.one/my/favorite/udate/1", routes.nativeReadVerificationUrl(nav.currentBackStackEntry!!.id))
                routes.clearNativeReadVerification(nav.currentBackStackEntry!!.id)
                assertTrue(nav.popBackStack())
            }
            composeRule.waitUntil(10_000) { navReference.get().currentDestination?.route == Routes.Detail &&
                navReference.get().currentBackStackEntry?.savedStateHandle?.get<Boolean>(DetailFavoriteReadPendingKey) != true }
            composeRule.onNodeWithText(context.getString(R.string.detail_website_favorites_refresh)).assertDoesNotExist()
            main {
                assertNull(navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey))
                assertEquals("Cancelling verification cannot replay public metadata", metadataBeforeCancel,
                    requests.count { it.url.path == "/detail/24680.html" })
                holdFavorites.set(true)
            }
            openFavoriteRefresh()
            waitForRecoveryGate("process-recreation favorites physical endpoint", heldFavoriteEntered)
            main {
                heldFavoriteEntered.await()
                val origin = navReference.get().currentBackStackEntry!!
                assertEquals(true, origin.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey))
                assertNull(origin.savedStateHandle.get<String>(NativeReadSessionOnlyKey))
                val requestsBeforeSnapshot = requests.size
                flow.modern.libraryMirrorSnapshot(sourceId)
                assertTrue("Passive Library must not cancel or replace the held foreground favorites read", flow.modern.working)
                assertEquals(true, origin.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey))
                assertNull(flow.modern.failure)
                assertFalse(flow.modern.cookieMetadataPromptVisible)
                assertEquals(requestsBeforeSnapshot, requests.size)
                origin.savedStateHandle[NativeReadRenewalRetryKey] = 7L // Saved token without recreated admission.
            }
            val favoritesBeforeRecreation = requests.count { it.url.path == "/my/favorite/udate/1" }
            val abandonedNavigationModels = navigationModels
            val abandonedNavController = navReference.get()
            val abandonedDetailOwner = detailReference.get()
            main {
                abandonedFlow = flow
                flow = newFlow()
                assertNull(flow.selectedBook)
                assertTrue("Process recreation must replace the ephemeral flow", flow !== abandonedFlow)
                navigationModels = ViewModelStore()
                assertTrue("Process recreation must replace entry ViewModel storage", navigationModels !== abandonedNavigationModels)
                expectedCookie.set(initialCookie)
            }
            // Save/restore the real NavHost while replacing ephemeral flow and entry ViewModels, as process loss does.
            restoration.emulateSavedInstanceStateRestore()
            main { abandonedNavigationModels.clear(); abandonedFlow?.close(); abandonedFlow = null }
            composeRule.waitUntil(10_000) {
                val restoredNavController = navReference.get()
                val restoredDetailOwner = detailReference.get()
                restoredNavController !== abandonedNavController && restoredDetailOwner !== abandonedDetailOwner &&
                    restoredNavController.currentDestination?.route == Routes.Detail && flow.selectedBook?.identity == book.identity &&
                    restoredDetailOwner.selectedBook?.identity == book.identity && restoredDetailOwner.state is SourceBookState.Content &&
                    restoredDetailOwner.directoryState is SourceBookState.Content && !flow.modern.working
            }
            composeRule.onNodeWithText(context.getString(R.string.detail_website_favorites_status)).assertDoesNotExist()
            main {
                assertEquals(book.identity, flow.selectedBook?.identity)
                assertNull(navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(DetailFavoriteReadPendingKey))
                assertEquals(true, navReference.get().currentBackStackEntry!!.savedStateHandle.get<Boolean>(RemoteBookMembershipKey))
                assertEquals("The same durable actor keeps display membership without live write authority", true,
                    flow.modern.favoritePresence(installed, book.identity))
                assertFalse("Recreation cannot authenticate a website write", flow.modern.authenticated)
                assertTrue("The retained mirror is available independently of live write authority", flow.remoteMirrorSnapshot(installed) != null)
                assertEquals("Recreation must never replay abandoned private favorites", favoritesBeforeRecreation,
                    requests.count { it.url.path == "/my/favorite/udate/1" })
                assertEquals("Incidental Detail entry must not eagerly prepare a protected account", 0,
                    requests.count { it.url.path == "/my/view" })
                assertTrue(library.libraryEntries().isEmpty() && library.readLaterEntries().isEmpty())
                assertNull(library.progress(book.identity))
                assertTrue(requests.all { it.method == NetworkMethod.GET })
            }
            if (installed.publisherIdentity is org.tsuyomi.source.extensionmanager.HxpPublisherIdentity.Signed) {
                composeRule.onNodeWithContentDescription("更多加入选项").performClick()
                composeRule.onNodeWithTag("detail-apply-website-destination").assertIsSelected().performClick()
                composeRule.waitUntil(10_000) { !flow.modern.working && flow.modern.authenticated }
                composeRule.onNodeWithTag("detail-website-add-pin-local-checkbox").assertIsDisplayed()
                composeRule.onNodeWithText("取消").performClick()
                composeRule.waitForIdle()
                main {
                    assertEquals("Account preflight must not refresh the mirror", favoritesBeforeRecreation,
                        requests.count { it.url.path == "/my/favorite/udate/1" })
                    assertEquals(1, requests.count { it.url.path == "/my/view" })
                    assertTrue(requests.all { it.method == NetworkMethod.GET })
                    assertTrue(library.libraryEntries().isEmpty())
                }
            }
            composeRule.waitUntil(10_000) { !flow.modern.working }
            val accountReadsBeforeAnonymous = requests.count { it.url.path == "/my/view" }
            val favoritesBeforeAnonymous = requests.count { it.url.path == "/my/favorite/udate/1" }
            main { anonymousAccount.set(true) }
            openFavoriteRefresh()
            composeRule.waitUntil(10_000) { !flow.modern.working && flow.modern.failure == "login-required" &&
                navReference.get().currentBackStackEntry?.savedStateHandle?.get<Boolean>(DetailFavoriteReadPendingKey) != true }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(context.getString(R.string.detail_website_favorites_status)).assertIsDisplayed()
            composeRule.onNodeWithText(context.getString(R.string.title_verification)).assertIsDisplayed()
            main {
                assertEquals("login-required", flow.modern.failure)
                assertTrue("Terminal login failure must remain owned by current Detail favorites",
                    flow.modern.ownsReadFailure("favorites", navReference.get().currentBackStackEntry!!.id))
                assertFalse("A terminal login failure cannot establish live account authority", flow.modern.authenticated)
                if (installed.publisherIdentity is org.tsuyomi.source.extensionmanager.HxpPublisherIdentity.Signed) {
                    assertEquals("login-required", flow.modern.favoriteWriteUnavailableReason(installed, present = true))
                }
                assertEquals("A failed refresh under unchanged custody is not evidence that the book was removed", true,
                    flow.modern.favoritePresence(installed, book.identity))
                assertEquals("Explicit favorites recovery must not make an independent account request", accountReadsBeforeAnonymous,
                    requests.count { it.url.path == "/my/view" })
                assertEquals("Only the explicit favorites recovery may request the protected list", favoritesBeforeAnonymous + 1,
                    requests.count { it.url.path == "/my/favorite/udate/1" })
            }
            composeRule.onNodeWithContentDescription("更多加入选项").performClick()
            composeRule.onNodeWithText(context.getString(org.tsuyomi.feature.book.R.string.book_verify_favorites)).performClick()
            composeRule.waitUntil(5_000) { navReference.get().currentDestination?.route == Routes.Verification }
            main { navReference.get().popBackStack() }
            composeRule.waitForIdle()
            assertTrue(requests.all { it.method == NetworkMethod.GET })
        } finally {
            publicationRelease.complete(Unit)
            replacementFavoriteRelease.complete(Unit)
            heldFavoriteRelease.complete(Unit)
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { navigationModels.clear(); models.clear(); abandonedFlow?.close(); flow.close(); covers.clear() }
        }
    }

    @Test
    fun confirmedCredentialBoundTargetRetiresWithNativeCookieCustody() = exerciseConfirmedTarget(pinConflict = false)

    @Test
    fun confirmedNativeTargetSurvivesLocalPinConflictWithoutRepeatingWebsiteAction() = exerciseConfirmedTarget(pinConflict = true)

    private fun exerciseConfirmedTarget(pinConflict: Boolean) = runBlocking {
        val installed = installCredentialBoundEsjFixture()
        assumeTrue("Requires the unchanged signed ESJ archive and publisher-key input",
            installed.publisherIdentity is org.tsuyomi.source.extensionmanager.HxpPublisherIdentity.Signed)
        withContext(Dispatchers.Main.immediate) {
            val sourceId = installed.manifest.sourceId.value
            val book = summary(sourceId, "24680", "Controlled favorite").copy(canonicalUrl = "https://www.esjzone.one/detail/24680.html")
            val cookie = "fixture_session=confirmed-target"
            VerifiedBrowserSessionStore(context).put(SourceCredentialPartition(sourceId, HttpsOrigin("https://www.esjzone.one")),
                VerifiedBrowserSession(cookie, "fixture-webview-agent/1", cookieInfo = listOf("$cookie; Domain=www.esjzone.one; Path=/; Secure; HttpOnly")))
            var favoriteReads = 0
            var allReads = 0
            suspend fun respond(request: HostHttpRequest): HostHttpResponse {
                require(request.method == NetworkMethod.GET && request.url.host == "www.esjzone.one")
                allReads++
                val account = """<nav class="navbar"><a class="dropdown-toggle" href="/my/view">ControlledDetail<span>3104 EXP</span></a></nav>"""
                val content = when (request.url.path) {
                    "/my/view" -> account
                    "/my/favorite/udate/1" -> {
                        favoriteReads++
                        """$account<div class="table-responsive"><table><tbody><tr><td><div class="product-info"><div class="product-title"><a href="/detail/24680.html">Controlled favorite</a></div></div></td></tr></tbody></table></div><ul class="pagination"><li class="active"><a href="/my/favorite/udate/1">1</a></li><li class="disabled"><span>下一頁</span></li></ul>"""
                    }
                    "/detail/24680.html" -> """<div class="container"><h2>Controlled favorite</h2><ul class="book-detail"><li><label>狀態：</label>連載</li></ul><div class="description"><p>Controlled description</p></div><div id="chapterList"><a href="/forum/24680/91.html">Chapter 91</a></div></div>"""
                    else -> error("Unexpected request outside the confirmed target")
                }
                val headers = if (request.url.path == "/detail/24680.html") HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8",
                    "Set-Cookie" to "fixture_session=rotated-target; Path=/; Secure; HttpOnly")
                    else HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8")
                return HostHttpResponse(200, request.url, headers,
                    """<!doctype html><html><head><link rel="canonical" href="https://www.esjzone.one${request.url.path}"></head><body>$content</body></html>""".toByteArray())
            }
            val wire = object : HostHttpTransport, HostNativeSingleHandoffTransport {
                override suspend fun execute(request: HostHttpRequest) = respond(request)
                override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
                    requireNotNull(request.nativeAcceptance).invoke()
                    return respond(request)
                }
            }
            lateinit var flow: SourceFlowController
            fun newFlow() = controller { pkg ->
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) },
                    favoriteWriteAdmission = { lease -> flow.modern.admitFavoriteWrite(pkg, lease) })
                ExtensionSourceFlowSession(client, { throw AssertionError("No legacy browser read") },
                    SourceGatewayFactory.searchCredentialAuthority(context, pkg), SourceGatewayFactory.credentialStorageRevision(context, pkg))
            }
            val originalLibrary = library
            val databaseName = "esj-shelf-${java.util.UUID.randomUUID()}"
            fun openShelfDb() = Room.databaseBuilder(context, TsuyomiDatabase::class.java, databaseName).build()
            var shelfDb = openShelfDb()
            library = RoomLibraryRepository(shelfDb)
            flow = newFlow()
            try {
                library.saveSourceRemotePolicy(requireNotNull(originalLibrary.sourceRemotePolicy(sourceId)))
                val availability = requireNotNull(originalLibrary.sourceAvailability(sourceId))
                library.setSourceAvailability(sourceId, availability.verifiedVersion, availability.available, availability.generation)
                flow.open(installed)
                flow.prepareBook(book)
                assertNull(flow.modern.favoritePresence(installed, book.identity))
                assertEquals("account-unconfirmed", flow.modern.favoriteWriteUnavailableReason(installed, true))
                library.setFavoritesPullEnabled(sourceId, false)
                val options = requireNotNull(library.sourceRemotePolicy(sourceId))
                val detail = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                var foreground = true
                val abandoned = requireNotNull(detail.prepareFavoriteAdd(installed, book, options) { foreground })
                foreground = false
                assertNull(abandoned())
                assertEquals(0, allReads)
                flow.modern.isOnlineCheck = { false }
                val offline = requireNotNull(detail.prepareFavoriteAdd(installed, book, options) { true })
                assertNull(offline())
                assertEquals("network:OFFLINE", flow.modern.failure)
                assertEquals(0, allReads)
                flow.modern.isOnlineCheck = { true }
                val prepare = requireNotNull(detail.prepareFavoriteAdd(installed, book, options) { true })
                val lease = requireNotNull(prepare())
                assertNull(prepare())
                assertEquals("Preflight must not fetch the list", 0, favoriteReads)
                assertNull(detail.favoritePresence(installed, book.identity))
                if (pinConflict) {
                    withContext(Dispatchers.IO) {
                        shelfDb.openHelper.writableDatabase.execSQL(
                            "CREATE TRIGGER block_pin BEFORE INSERT ON library_entries BEGIN SELECT RAISE(ABORT, 'isolated'); END")
                    }
                    val result = try {
                        flow.modern.setFavorite(book, true, lease, pinLocalBook = true) { true }
                    } finally {
                        withContext(Dispatchers.IO) { shelfDb.openHelper.writableDatabase.execSQL("DROP TRIGGER block_pin") }
                    }
                    assertEquals(RemoteMutationUiResult.Failure("remote-confirmed-local-pin-failed"), result)
                    val owner = SourceGatewayFactory.durableOwner(context, installed)
                    val record = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId, owner))
                    assertEquals(org.tsuyomi.shared.librarydomain.RemoteReconciliationState.CONFIRMED, record.state)
                    assertFalse(library.libraryEntry(book.identity)?.localMembership == true)
                    val requests = allReads
                    library.pinRemoteBook(book.identity, Instant.now())
                    assertTrue(requireNotNull(library.libraryEntry(book.identity)).localMembership)
                    assertEquals(record, library.bookReconciliation(sourceId, book.identity.remoteBookId, owner))
                    assertEquals(requests, allReads)
                    assertEquals(1, favoriteReads)
                    detail.dispose()
                    return@withContext
                }
                detail.addBookToWebsite(book, lease)
                assertEquals(org.tsuyomi.feature.book.DetailMutationReason.ALREADY_PRESENT, detail.mutation?.reason)
                assertEquals(true, detail.favoritePresence(installed, book.identity))
                assertEquals(false, flow.modern.confirmedFavoriteChanged(installed, book.identity))
                assertEquals("Confirmed target must not launch an unrelated full pull", 1, favoriteReads)
                assertTrue("A target never fabricates a complete mirror", flow.modern.favorites.isEmpty())
                val requestsBeforeReplay = allReads
                assertEquals(RemoteMutationUiResult.Failure("favorite-owner-retired"), flow.modern.setFavorite(book, true, lease))
                assertEquals("A consumed Detail intent cannot replay its prerequisite or write", requestsBeforeReplay, allReads)
                assertTrue(flow.requestDetail(book) is SourceBookState.Content)
                assertTrue("Public metadata need not retire browser account readiness", flow.modern.canPublishSourceResult(sourceId))
                assertEquals("The same saved actor keeps display-only membership", true, detail.favoritePresence(installed, book.identity))
                assertNull("The live target confirmation must retire with native custody", flow.modern.confirmedFavoriteChanged(installed, book.identity))
                assertNull("The old receipt cannot survive retired native custody", detail.mutation)
                assertFalse("Retained target membership is not native COPY authority", flow.modern.canCopyFavoriteShelf())
                assertEquals("Public metadata cannot implicitly refresh private favorites", 1, favoriteReads)
                detail.dispose()

                // Save under the response-evolved native cookie jar, then recreate both durable and live owners.
                library.setFavoritesPullEnabled(sourceId, true)
                flow.modern.pullFavorites()
                assertNull(flow.modern.failure)
                val saved = requireNotNull(flow.remoteMirrorSnapshot(installed))
                assertEquals(listOf(book.identity), saved.books.map { it.book.identity })
                assertTrue(flow.modern.canCopyFavoriteShelf())
                val observedAt = requireNotNull(flow.modern.favoritesObservedAt).toEpochMilli()
                val requestsBeforeReopen = allReads
                flow.close()
                shelfDb.close()
                shelfDb = openShelfDb()
                library = RoomLibraryRepository(shelfDb)
                flow = newFlow()
                assertEquals(saved, flow.remoteMirrorSnapshot(installed)) // Library need not open Browse.
                flow.open(installed)
                flow.modern.restoreFavorites()
                assertEquals(listOf(book.identity), flow.modern.favorites.map { it.identity })
                assertEquals(observedAt, flow.modern.favoritesObservedAt?.toEpochMilli())
                assertEquals(saved, flow.remoteMirrorSnapshot(installed))
                assertFalse("Reopen restores display, not native COPY or account authority", flow.modern.canCopyFavoriteShelf())
                assertFalse(flow.modern.authenticated)
                assertEquals(requestsBeforeReopen, allReads)
            } finally {
                flow.close()
                shelfDb.close()
                library = originalLibrary
                context.deleteDatabase(databaseName)
            }
        }
    }

    @Test
    fun ordinaryLoginRetainsLegacySessionWhenCookieMetadataProviderIsUnsupported() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            assumeTrue("Requires a WebView without cookie scope metadata support",
                !ControlledWebLoginSession.isCookieMetadataSupported())
            val provider = requireNotNull(android.webkit.WebView.getCurrentWebViewPackage())
            android.util.Log.i("OldWebViewRecovery", "API ${android.os.Build.VERSION.SDK_INT}; ${provider.packageName} ${provider.versionName}")
        }
        val installed = installCredentialBoundEsjFixture()
        assumeTrue("Requires the unchanged signed ESJ archive", installed.publisherIdentity is org.tsuyomi.source.extensionmanager.HxpPublisherIdentity.Signed)
        val browserHost = AtomicReference<FrameLayout>()
        composeRule.setContent {
            AndroidView(factory = { FrameLayout(it).also(browserHost::set) }, modifier = Modifier.fillMaxSize())
        }
        composeRule.waitForIdle()
        withContext(Dispatchers.Main.immediate) {
            val sourceId = installed.manifest.sourceId.value
            val book = summary(sourceId, "24680", "Controlled favorite").copy(canonicalUrl = "https://www.esjzone.one/detail/24680.html")
            val previewBook = summary(sourceId, "24681", "Preview favorite")
            val knownPreviewBook = summary(sourceId, "24682", "Preview title, not authoritative")
            val previewRows = listOf(previewBook, knownPreviewBook).joinToString("") { item ->
                """<tr><td><div class="product-info"><div class="product-title"><a href="/detail/${item.identity.remoteBookId}.html">${item.title}</a></div></div></td></tr>"""
            }
            val origin = HttpsOrigin("https://www.esjzone.one")
            val partition = SourceCredentialPartition(sourceId, origin)
            val sessions = VerifiedBrowserSessionStore(context)
            val saved = VerifiedBrowserSession("fixture_session=legacy-login", "fixture-legacy-agent/1")
            sessions.put(partition, saved)
            lateinit var flow: SourceFlowController
            flow = controller { pkg ->
                val wire = object : HostHttpTransport, HostNativeSingleHandoffTransport {
                    override suspend fun execute(request: HostHttpRequest): HostHttpResponse =
                        throw AssertionError("Metadata admission and ordinary browser opening must not issue an ordinary request")
                    override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse =
                        throw AssertionError("Metadata admission and ordinary browser opening must not issue a native request")
                }
                val client = SourceExtensionClient.open(pkg, SourceGatewayFactory.create(context, pkg, wire, directActionTokens),
                    nativeReadLease = { operation, identity, chapter -> flow.modern.nativeReadLease(pkg, operation, identity, chapter) })
                ExtensionSourceFlowSession(client, { throw AssertionError("No legacy browser read") },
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
                graph = createGraph(startDestination = Routes.SourceHome) {
                    composable(Routes.SourceHome) {}; composable(Routes.Verification) {}
                }
            }
            val covers = SourceCoverCache(context)
            val routes = SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {})
            try {
                flow.open(installed)
                library.setFavoritesPullEnabled(sourceId, true)
                flow.prepareBook(book)
                assertEquals(RemoteAddUiResult.LocalOnly, flow.addSelectedBook(null))
                val retainedLocalContent = library.libraryEntries()
                assertEquals(listOf(book.identity), retainedLocalContent.map { it.book.identity })
                val home = requireNotNull(nav.currentBackStackEntry)
                val authorityGeneration = flow.modern.authorityGeneration
                assertNull(flow.modern.libraryMirrorSnapshot(sourceId))
                assertNull("Passive Library entry must not create a global metadata failure", flow.modern.failure)
                assertNull(flow.modern.receipt)
                assertNull(flow.modern.cookieMetadataRequiredPackage)
                assertFalse(flow.modern.cookieMetadataPromptVisible)
                assertFalse(flow.modern.cookieMetadataProviderUnsupported)
                assertFalse(flow.modern.verificationNavigationBlocked)
                assertFalse(flow.modern.working)
                assertEquals("Unavailable custody must be checked before shared authority preparation",
                    authorityGeneration, flow.modern.authorityGeneration)
                assertEquals(saved, requireNotNull(sessions.getSnapshot(partition)).session)
                assertEquals("Metadata-incomplete mirror custody must not hide independent local content",
                    retainedLocalContent, library.libraryEntries())

                // Explicit protected reads retain their actionable prerequisite and never reach transport.
                for (read in listOf<suspend () -> Unit>(
                    { flow.modern.checkAccount(home.id) },
                    { flow.modern.pullFavorites(home.id) },
                    { flow.modern.pullHistory(home.id) },
                )) {
                    read()
                    assertEquals("cookie-metadata-provider-unsupported", flow.modern.failure)
                    assertEquals(installed, flow.modern.cookieMetadataRequiredPackage)
                    assertTrue(flow.modern.cookieMetadataPromptVisible)
                    routes.navigateToCookieMetadataCompletion()
                    assertEquals(home.id, nav.currentBackStackEntry?.id)
                    assertTrue(flow.modern.cookieMetadataProviderUnsupported)
                    assertTrue(flow.modern.cookieMetadataPromptVisible)
                    flow.modern.dismissCookieMetadataPrompt()
                    val receipt = flow.modern.receipt
                    val blocked = flow.modern.verificationNavigationBlocked
                    assertNull(flow.modern.libraryMirrorSnapshot(sourceId))
                    assertEquals("A passive read must retain the explicit operation's failure",
                        "cookie-metadata-provider-unsupported", flow.modern.failure)
                    assertEquals(installed, flow.modern.cookieMetadataRequiredPackage)
                    assertTrue(flow.modern.cookieMetadataProviderUnsupported)
                    assertFalse("Passive Library entry must not reopen a dismissed modal", flow.modern.cookieMetadataPromptVisible)
                    assertEquals(receipt, flow.modern.receipt)
                    assertEquals(blocked, flow.modern.verificationNavigationBlocked)
                    assertEquals(saved, requireNotNull(sessions.getSnapshot(partition)).session)
                    assertEquals(retainedLocalContent, library.libraryEntries())
                }
                val options = requireNotNull(library.sourceRemotePolicy(sourceId))
                assertNull("Explicit write custody must remain blocked", flow.modern.captureFavoriteAction(installed, book, true, options))
                assertEquals(installed, flow.modern.cookieMetadataRequiredPackage)
                assertTrue(flow.modern.cookieMetadataPromptVisible)
                flow.modern.dismissCookieMetadataPrompt()

                // This is the same owner callback used by the ordinary More > Login action.
                routes.navigateToVerification()
                val verification = requireNotNull(nav.currentBackStackEntry)
                assertEquals(Routes.Verification, nav.currentDestination?.route)
                assertEquals(home.id, nav.previousBackStackEntry?.id)
                assertNull(verification.savedStateHandle.get<Boolean>(CookieMetadataVerificationKey))
                assertNull(verification.savedStateHandle.get<Boolean>(NativeReadVerificationKey))
                assertEquals(sourceId, verification.savedStateHandle.get<String>(VerificationSourceIdKey))
                assertEquals(installed.packageSha256, verification.savedStateHandle.get<String>(VerificationPackageShaKey))
                val browser = ControlledWebLoginSession(context, sourceId, installed.manifest.capabilities.webLogin.origins,
                    SourceCredentialStore(context),
                    requireCookieMetadata = verification.savedStateHandle.get<Boolean>(CookieMetadataVerificationKey) == true)
                try {
                    val view = browser.open(origin.canonical)
                    // Match the existing offline browser seam: never attach or send a page request.
                    view.settings.blockNetworkLoads = true
                    assertNull(view.parent)
                    assertEquals(saved.userAgent, view.settings.userAgentString)
                    assertTrue(android.webkit.CookieManager.getInstance().getCookie(origin.canonical).orEmpty()
                        .contains(saved.requestCookies))
                } finally { browser.cancel() }
                assertEquals(saved, requireNotNull(sessions.getSnapshot(partition)).session)
                assertTrue(nav.navigateUp())
                routes.navigateToCookieMetadataCompletion()
                assertEquals("Explicit completion remains blocked on the original native entry", home.id, nav.currentBackStackEntry?.id)
                assertEquals(installed, flow.modern.cookieMetadataRequiredPackage)
                assertTrue(flow.modern.cookieMetadataProviderUnsupported)
                assertTrue(flow.modern.cookieMetadataPromptVisible)
                assertEquals(saved, requireNotNull(sessions.getSnapshot(partition)).session)
                assertEquals(retainedLocalContent, library.libraryEntries())

                // Pull the signed exact GET in a live browser with no legacy attributes replayed.
                flow.modern.pullFavorites(home.id)
                assertTrue(routes.cookieReadPreviewAvailable())
                routes.navigateToCookieReadPreviewOrLogin()
                val preview = requireNotNull(nav.currentBackStackEntry)
                assertEquals(true, preview.savedStateHandle.get<Boolean>(CookieReadPreviewKey))
                val url = requireNotNull(routes.admitCookieReadPreviewUrl(preview.id))
                assertEquals("https://www.esjzone.one/my/favorite/udate/1", url)
                val readBrowser = ControlledWebLoginSession(context, sourceId, installed.manifest.capabilities.webLogin.origins,
                    SourceCredentialStore(context), restoreIncompleteSession = false)
                try {
                    val loginUrl = "${origin.canonical}/"
                    val view = readBrowser.open(loginUrl)
                    assertFalse(android.webkit.CookieManager.getInstance().getCookie(url).orEmpty().contains(saved.requestCookies))
                    val delegate = view.webViewClient
                    var finishedUrl: String? = null
                    view.webViewClient = object : android.webkit.WebViewClient() {
                        override fun shouldInterceptRequest(view: android.webkit.WebView, request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse {
                            val accepted = request.isForMainFrame && request.method == "GET"
                            val html = if (!accepted) null else when (request.url.toString()) {
                                loginUrl -> """<html><body><button id="login" onclick="document.cookie='preview_session=fixture; Path=/; Secure'">Fixture login</button></body></html>"""
                                url -> """<!doctype html><html><head><link rel="canonical" href="$url"></head><body><nav class="navbar"><a class="dropdown-toggle" href="/my/view">ControlledDetail<span>3104 EXP</span></a></nav><div class="table-responsive"><table><tbody>$previewRows</tbody></table></div><ul class="pagination"><li class="active"><a href="/my/favorite/udate/1">1</a></li><li class="disabled"><span>下一頁</span></li></ul><script>if (!document.cookie.includes('preview_session=fixture')) document.body.innerHTML = 'Signed out';</script></body></html>"""
                                else -> null
                            }
                            return android.webkit.WebResourceResponse("text/html", "utf-8", if (html != null) 200 else 404,
                                if (html != null) "OK" else "Not Found", mapOf("Cache-Control" to "no-store"), html.orEmpty().byteInputStream())
                        }

                        override fun shouldOverrideUrlLoading(view: android.webkit.WebView, request: android.webkit.WebResourceRequest) =
                            delegate.shouldOverrideUrlLoading(view, request)

                        override fun onPageStarted(view: android.webkit.WebView, url: String, favicon: Bitmap?) {
                            finishedUrl = null
                            delegate.onPageStarted(view, url, favicon)
                        }

                        override fun onPageCommitVisible(view: android.webkit.WebView, url: String) {
                            delegate.onPageCommitVisible(view, url)
                        }

                        override fun onPageFinished(view: android.webkit.WebView, url: String) {
                            delegate.onPageFinished(view, url)
                            finishedUrl = url
                        }

                        override fun onReceivedHttpError(view: android.webkit.WebView, request: android.webkit.WebResourceRequest, response: android.webkit.WebResourceResponse) =
                            delegate.onReceivedHttpError(view, request, response)

                        override fun onReceivedError(view: android.webkit.WebView, request: android.webkit.WebResourceRequest, error: android.webkit.WebResourceError) =
                            delegate.onReceivedError(view, request, error)

                        override fun onRenderProcessGone(view: android.webkit.WebView, detail: android.webkit.RenderProcessGoneDetail) =
                            delegate.onRenderProcessGone(view, detail)
                    }
                    // No pending Compose recompose may gate the attachment-triggered first GET.
                    val host = requireNotNull(browserHost.get())
                    assertTrue("The fixture host must already be attached", host.isAttachedToWindow)
                    host.addView(view, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                    assertTrue("The controlled WebView must attach before loading the login fixture", view.isAttachedToWindow)
                    val clicked = withTimeoutOrNull(5_000) {
                        while (finishedUrl != loginUrl || view.url != loginUrl || view.progress != 100) kotlinx.coroutines.delay(16)
                        kotlinx.coroutines.suspendCancellableCoroutine<String> { continuation ->
                            view.evaluateJavascript("if (document.readyState === 'complete' && document.getElementById('login')) { document.getElementById('login').click(); true; } else { false; }") {
                                continuation.resumeWith(Result.success(it.orEmpty()))
                            }
                        }
                    }
                    assertEquals("Fixture login document did not settle (finished=$finishedUrl, progress=${view.progress})", "true", clicked)
                    val cookies = android.webkit.CookieManager.getInstance()
                    assertTrue(cookies.getCookie(loginUrl).orEmpty().contains("preview_session=fixture"))
                    assertTrue(cookies.getCookie(url).orEmpty().contains("preview_session=fixture"))
                    assertEquals(url, routes.admitCookieReadPreviewUrl(preview.id))
                    readBrowser.openVerifiedPage(url, exact = true) { routes.cookieReadPreviewUrl(preview.id) == url }
                    val generation = checkNotNull(withTimeoutOrNull(5_000) {
                        while (finishedUrl != url || view.url != url || readBrowser.renewalGeneration() == null) kotlinx.coroutines.delay(16)
                        readBrowser.renewalGeneration()
                    }) { "Fixture favorites GET lacked a settled exact binding (finished=$finishedUrl, progress=${view.progress})" }
                    val page = requireNotNull(readBrowser.captureCurrentPage(64 * 1024, requireRequestBinding = true))
                    readBrowser.observeFavoritePreviewSession(url)
                    assertTrue(routes.useCookieReadPreview(preview.id, page) { readBrowser.renewalGeneration() == generation }.accepted)
                    assertNull(routes.cookieReadPreviewDisplay(home.id))
                    assertNull("A preview signed in as a different actor cannot claim the prior saved session",
                        readBrowser.savedFavoritePreviewRevision(url))
                    assertNull(flow.modern.libraryMirrorSnapshot(sourceId))
                    routes.completeCookieReadPreview(preview.id)
                } finally {
                    readBrowser.cancel()
                }
                assertEquals(home.id, nav.currentBackStackEntry?.id)
                assertEquals(setOf(previewBook.identity, knownPreviewBook.identity),
                    routes.cookieReadPreviewDisplay(home.id)?.books?.map { it.identity }?.toSet())
                assertFalse(flow.modern.authenticated)
                flow.modern.restoreFavorites()
                assertTrue(flow.modern.favorites.isEmpty())
                val cold = controller { throw AssertionError("Library root must not open a source producer") }
                try {
                    assertNull(cold.remoteMirrorSnapshot(installed))
                    assertFalse(cold.modern.authenticated)
                } finally { cold.close() }
                assertNull(flow.modern.captureFavoriteAction(installed, book, true, options))
                assertEquals(retainedLocalContent, library.libraryEntries())
                assertEquals(saved, requireNotNull(sessions.getSnapshot(partition)).session)
                val visiblePreview = requireNotNull(routes.cookieReadPreviewDisplay(home.id))
                val fresh = visiblePreview.books.single { it.identity == previewBook.identity }
                val known = visiblePreview.books.single { it.identity == knownPreviewBook.identity }
                assertNull(library.book(fresh.identity))
                assertTrue(routes.keepFavoritePreviewBook(home.id, visiblePreview, fresh))
                assertTrue(library.libraryEntry(fresh.identity)?.localMembership == true)
                assertNull(library.book(fresh.identity)?.coverUrl)

                library.saveBook(LibraryBook(known.identity, "Retained authoritative book", SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME,
                    author = "Known author", coverUrl = "https://www.esjzone.one/cover/24682.jpg",
                    canonicalUrl = "https://www.esjzone.one/detail/24682.html", status = "ongoing", remoteTags = setOf("known-tag")))
                val retainedMetadata = requireNotNull(library.book(known.identity))
                assertFalse(library.libraryEntry(known.identity)?.localMembership == true)
                assertTrue(routes.keepFavoritePreviewBook(home.id, visiblePreview, known))
                assertTrue(library.libraryEntry(known.identity)?.localMembership == true)
                assertEquals(retainedMetadata, library.book(known.identity))
                assertNull("Local retention must not publish website membership", flow.remoteMirrorSnapshot(installed))
                assertFalse(flow.modern.authenticated)
                assertNull(flow.modern.captureFavoriteAction(installed, fresh, true, options))
                assertEquals(saved, requireNotNull(sessions.getSnapshot(partition)).session)
                routes.clearCookieReadPreviewDisplay(home.id)
                assertFalse(routes.keepFavoritePreviewBook(home.id, visiblePreview, fresh))

                // A real old provider saves ordinary name/value login, but never replaces full records.
                val exact = "fixture_session=full-login"
                val full = VerifiedBrowserSession(exact, saved.userAgent, listOf("$exact; Domain=www.esjzone.one; Path=/; Secure; HttpOnly"))
                for (before in listOf(saved, full)) {
                    sessions.put(partition, before)
                    val credentialStore = SourceCredentialStore(context)
                    val completion = InteractiveCredentialCompletion(context, installed, credentialStore)
                    val login = ControlledWebLoginSession(context, sourceId, installed.manifest.capabilities.webLogin.origins,
                        credentialStore, handoverBinding = completion.binding, restoreSavedCredentials = false)
                    try {
                        val view = login.open(origin.canonical)
                        view.settings.blockNetworkLoads = true
                        val entered = "fixture_session=explicit-login"
                        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { continuation ->
                            android.webkit.CookieManager.getInstance().setCookie(origin.canonical, "$entered; Path=/; Secure; HttpOnly") { accepted ->
                                continuation.resumeWith(if (accepted) Result.success(Unit) else Result.failure(AssertionError("Fixture cookie rejected")))
                            }
                        }
                        suspend fun complete() = completion.save(login.captureCredentials(), requireNotNull(login.openedGeneration),
                            login.openedRevisions, renewal = false) { true }
                        if (before.cookieInfo == null) {
                            complete()
                            val updated = requireNotNull(sessions.getSnapshot(partition)).session
                            assertEquals(entered, updated.requestCookies)
                            assertEquals(view.settings.userAgentString, updated.userAgent)
                            assertNull(updated.cookieInfo)
                        } else {
                            val failure = runCatching { complete() }.exceptionOrNull() as? CredentialPreviewOnly
                            assertEquals(org.tsuyomi.core.webview.CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE, failure?.metadataFailure)
                            assertNull(sessions.getSnapshot(partition))
                            assertEquals(org.tsuyomi.core.security.SourceCredentialHandoverKind.REVERIFICATION_REQUIRED,
                                credentialStore.handoverState(sourceId).kind)
                        }
                    } finally {
                        login.cancel()
                        // Independent synthetic cases above seed legacy records deliberately.
                        credentialStore.restoreHandoverActivationSnapshot(sourceId, null)
                    }
                }
            } finally { models.clear(); flow.close(); covers.clear() }
        }
    }

    @Test
    fun detailAndDirectoryReasonsUseTypedClassificationWithoutRawDiagnostics() {
        val failure = androidx.compose.runtime.mutableStateOf(SourceBookState.Failure(SourceErrorCode.NETWORK_OFFLINE,
            org.tsuyomi.shared.sourcecontract.SourceDiagnostic("typed-detail-failure", "detail-network", "offline")))
        val rendered = AtomicReference<org.tsuyomi.feature.book.BookScreenState.Failure>()
        composeRule.setContent {
            rendered.set(failure.value.toBookScreenState { it } as org.tsuyomi.feature.book.BookScreenState.Failure)
        }
        fun expect(code: SourceErrorCode, diagnostic: String, resource: Int, verification: Boolean = false) {
            composeRule.runOnIdle {
                failure.value = SourceBookState.Failure(code,
                    org.tsuyomi.shared.sourcecontract.SourceDiagnostic("typed-directory-failure", "directory-classify", diagnostic))
            }
            composeRule.waitForIdle()
            val result = rendered.get()
            assertEquals(context.getString(resource), result.message)
            assertEquals(verification, result.verificationRequired)
            assertFalse(requireNotNull(result.message).contains(diagnostic))
        }
        expect(SourceErrorCode.NETWORK_OFFLINE, "network-offline", R.string.source_book_network_offline)
        expect(SourceErrorCode.NETWORK_TIMEOUT, "network-timeout", R.string.source_book_network_timeout)
        expect(SourceErrorCode.NETWORK_OFFLINE, "access-denied", R.string.source_book_access_denied)
        expect(SourceErrorCode.ORIGIN_NOT_GRANTED, "origin-not-granted", R.string.source_book_origin_not_granted)
        expect(SourceErrorCode.NETWORK_REDIRECT_DISALLOWED, "redirect-disallowed", R.string.source_book_network_blocked)
        expect(SourceErrorCode.NETWORK_OFFLINE, "method-rejected", R.string.source_book_method_rejected)
        expect(SourceErrorCode.SESSION_REQUIRED, "session-required", R.string.source_book_session_required, verification = true)
        expect(SourceErrorCode.VERIFICATION_REQUIRED, "verification-required", R.string.source_book_verification_required, verification = true)
        expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "invalid-directory", R.string.source_book_parse_failed)
        expect(SourceErrorCode.EXTENSION_RUNTIME_FAILURE, "unrecognized-diagnostic", R.string.source_book_failed)
    }

    private suspend fun installCredentialBoundEsjFixture(): org.tsuyomi.source.extensionmanager.VerifiedHxpPackage {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires sourceHistoryArchive and sourceHistoryArchiveSha256",
            args.keySet().any { it.startsWith("sourceHistory") })
        val input = File(requireNotNull(args.getString("sourceHistoryArchive")))
        val digest = requireNotNull(args.getString("sourceHistoryArchiveSha256"))
        require(digest.matches(Regex("[a-f0-9]{64}")) && input.isFile && input.length() in 1..2_097_152)
        val archiveBytes = input.readBytes()
        assertEquals("Use the frozen producer archive unchanged", digest,
            MessageDigest.getInstance("SHA-256").digest(archiveBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) })
        val publisherPublicKey = args.getString("sourceHistoryPublisherPublicKeyBase64")
        val expectedPublisherFingerprint = publisherPublicKey?.let { encoded ->
            require(encoded.matches(Regex("[A-Za-z0-9+/]{43}="))) { "Publisher input must be a canonical raw Ed25519 public key" }
            val decoded = Base64.getDecoder().decode(encoded)
            require(decoded.size == 32 && Base64.getEncoder().encodeToString(decoded) == encoded)
            MessageDigest.getInstance("SHA-256").digest(decoded).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        return withContext(Dispatchers.Main.immediate) {
            val archive = File(context.cacheDir, "external-protected-provider-test.hxp")
            try {
                archive.writeBytes(archiveBytes)
                fixtureInstaller.prepare(Uri.fromFile(archive), context.contentResolver)
                val suppliedPublisherKeyId = publisherPublicKey?.let { encoded ->
                    val required = fixtureInstaller.state as? BrowseUiState.PublisherKeyRequired
                    check(required != null) { "Public-key input must exercise production PublisherKeyRequired: ${fixtureInstaller.state}" }
                    assertNull(fixtureInstaller.activePackage)
                    fixtureInstaller.providePublisherKey(encoded)
                    required.keyId
                }
                val approval = fixtureInstaller.state as? BrowseUiState.Approval
                check(approval != null) { fixtureInstaller.state.toString() }
                assertEquals(digest, approval.packageSha256)
                if (expectedPublisherFingerprint != null) {
                    assertEquals(expectedPublisherFingerprint, approval.publisherFingerprint)
                    assertTrue("User-added signed publisher requires explicit non-official execution consent", approval.requiresNonOfficialConsent)
                    assertNull(fixtureInstaller.activePackage)
                }
                fixtureInstaller.approve(allowUnsignedRisk = publisherPublicKey == null, allowDowngrade = false,
                    allowNonOfficial = publisherPublicKey != null, expectedPackageSha256 = digest)
                check(fixtureInstaller.state is BrowseUiState.Installed) { fixtureInstaller.state.toString() }
                requireNotNull(fixtureInstaller.activePackage).also { installed ->
                    assertEquals(digest, installed.packageSha256)
                    if (expectedPublisherFingerprint != null) {
                        assertEquals(expectedPublisherFingerprint, installed.publisherFingerprint)
                        assertEquals(suppliedPublisherKeyId, installed.manifest.publisherKeyId)
                        assertEquals(PublisherTrust.USER_ADDED, installed.publisherTrust)
                        assertTrue((context.applicationContext as TsuyomiApplication).packageTrust.isApproved(installed))
                    }
                }
            } finally { archive.delete() }
        }
    }

}
