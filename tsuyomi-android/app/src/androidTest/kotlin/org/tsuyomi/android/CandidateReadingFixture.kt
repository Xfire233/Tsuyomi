/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.database.TsuyomiDatabase
import org.tsuyomi.core.media.api.*
import org.tsuyomi.core.network.*
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.reader.engine.ReaderDocumentSession
import org.tsuyomi.reader.engine.ReaderPresentation
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.*

/** External test-only publisher. No compiled extension, key or site response is an app asset. */
internal abstract class CandidateReadingFixture : SourceFlowInstrumentedTestFixture() {
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var root: File

    // Report a skip for each discovered method before the inherited storage setup runs.
    @get:Rule
    val candidateInputs: ExternalResource = object : ExternalResource() {
        override fun before() {
            assumeTrue("Requires frozen reading candidate", args.keySet().any { it.startsWith("candidate") })
            root = File(requireNotNull(args.getString("candidateRoot")))
            requireNotNull(args.getString("candidateIndexSha256"))
        }
    }
    protected val index by lazy {
        val data = File(root, "index.json").readBytes()
        assertEquals(args.getString("candidateIndexSha256"), sha(data))
        JSONObject(data.decodeToString())
    }
    protected fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun input(name: String): ByteArray = File(root, name).readBytes().also {
        assertEquals(name, index.getJSONObject("files").getString(name), sha(it))
    }

    private val dbName = "candidate-reading-${System.nanoTime()}.db"
    private val mediaDirectories = mutableSetOf<File>()
    @Before fun openLibrary() {
        database.close()
        database = Room.databaseBuilder(context, TsuyomiDatabase::class.java, dbName).build()
        library = RoomLibraryRepository(database)
        fixtureInstaller = SourceInstallController(context, library)
        CoverRepositoryFactory.evictAllMemory()
    }

    @After fun removeLibrary() {
        kotlinx.coroutines.runBlocking { NormalizedSourceStore.awaitAllInFlightWrites(context) }
        database.close()
        context.deleteDatabase(dbName)
        mediaDirectories.forEach(File::deleteRecursively)
    }

    protected suspend fun install(name: String): VerifiedHxpPackage {
        val file = File(context.cacheDir, "candidate-$name.hxp")
        try {
            withContext(Dispatchers.IO) { file.writeBytes(input("$name.hxp")) }
            fixtureInstaller.prepare(Uri.fromFile(file), context.contentResolver)
            val key = index.getString("publicKey")
            (fixtureInstaller.state as? BrowseUiState.PublisherKeyRequired)?.let {
                assertEquals("tsuyomi-p7-test-only", it.keyId)
                fixtureInstaller.providePublisherKey(key)
            }
            val approval = checkNotNull(fixtureInstaller.state as? BrowseUiState.Approval) { fixtureInstaller.state.toString() }
            assertEquals(index.getJSONObject("files").getString("$name.hxp"), approval.packageSha256)
            assertEquals(sha(Base64.getDecoder().decode(key)), approval.publisherFingerprint)
            assertTrue(approval.requiresNonOfficialConsent)
            fixtureInstaller.approve(allowDowngrade = false, allowNonOfficial = true, expectedPackageSha256 = approval.packageSha256)
            check(fixtureInstaller.state is BrowseUiState.Installed) { fixtureInstaller.state.toString() }
            return requireNotNull(fixtureInstaller.activePackage).also {
                assertEquals(approval.packageSha256, it.packageSha256)
                assertEquals(PublisherTrust.USER_ADDED, it.publisherTrust)
                assertEquals(index.getJSONObject("modules").getString(name), sha(it.readVerifiedEntryModule()))
            }
        } finally { file.delete() }
    }

    protected suspend fun reopen(pkg: VerifiedHxpPackage): VerifiedHxpPackage {
        NormalizedSourceStore.awaitAllInFlightWrites(context)
        withContext(Dispatchers.IO) { openLibrary() }
        fixtureInstaller.restoreInstalled()
        return requireNotNull(fixtureInstaller.resolveInstalledSource(pkg.manifest.sourceId.value)).also {
            assertEquals(pkg.packageSha256, it.packageSha256)
        }
    }

    protected val requests = CopyOnWriteArrayList<String>()
    @Volatile protected var body = "F003"
    private val illustration by lazy {
        ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
            try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { bitmap.recycle() }
            output.toByteArray()
        }
    }

    private inner class Wire(val book: BookIdentity.Remote, val offline: Boolean) :
        HostHttpTransport, HostNativeSingleHandoffTransport {
        override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
            requireNotNull(request.nativeAcceptance).invoke()
            return execute(request)
        }
        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            requests += request.url.toString()
            check(!offline && request.method == NetworkMethod.GET)
            val url = request.url
            val query = url.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            val bytes = when (url.host) {
                "www.wenku8.net" -> when (url.path) {
                    "/book/1234.htm" -> input("wenku-detail")
                    "/modules/article/reader.php" -> {
                        check(query["aid"] == "1234")
                        input(when (query["cid"]) {
                            null -> "wenku-directory"
                            "10004" -> body
                            "10002" -> "unselected"
                            else -> error("Unknown Wenku chapter $url")
                        })
                    }
                    else -> error("Unexpected Wenku path $url")
                }
                "www.esjzone.one" -> when (url.path) {
                    "/detail/24680.html" -> input("esj-detail")
                    "/forum/24680/91.html" -> input(body)
                    else -> error("Unexpected ESJ path $url")
                }
                "bbs.yamibo.com" -> if (query["goto"] == "findpost") {
                    val pid = requireNotNull(query["pid"])
                    val target = "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=${book.remoteBookId}&page=1&pid=$pid#pid$pid"
                    "<html><head><meta http-equiv='refresh' content='0;url=$target'></head><body>Resolution</body></html>".encodeToByteArray()
                } else {
                    check(query["module"] == "viewthread" && query["tid"] == book.remoteBookId && query["page"] == "1")
                    input(if (query["authorid"] == null) body else "$body-owner")
                }
                else -> error("Unexpected candidate origin $url")
            }
            val type = when {
                url.host == "www.wenku8.net" -> "text/html; charset=gb18030"
                query["module"] == "viewthread" -> "application/json; charset=utf-8"
                else -> "text/html; charset=utf-8"
            }
            return HostHttpResponse(200, url, HostResponseHeaders.of("Content-Type" to type), bytes)
        }
    }

    protected inner class Visit(val pkg: VerifiedHxpPackage, val book: SourceBookSummary, val offline: Boolean) {
        lateinit var sdk: SourceExtensionClient
        lateinit var flow: SourceFlowController
        lateinit var detail: SourceDetailRouteOwner
        val directory get() = (detail.directoryState as SourceBookState.Content<SourceDirectory>).value
        val chapter get() = directory.chapters.first()
        val media get() = requireNotNull(flow.readerMediaState)

        suspend fun mount(target: SourceChapter = chapter,
            observe: suspend (ReaderDocument, ReaderLocator?, SourceReaderRouteOwner) -> Unit) {
            val selected = requireNotNull(detail.chapterForReading(pkg, book.identity, target.chapterId))
            assertEquals(target, selected)
            flow.beginReaderSelection(selected)
            val state = SavedStateHandle(mapOf(
                ReaderSourceIdKey to book.identity.sourceId,
                ReaderPackageShaKey to pkg.packageSha256,
                ReaderGrantKey to pkg.effectiveGrantFingerprint.orEmpty(),
                ReaderHandoverGenerationKey to SourceGatewayFactory.savedNavigationGeneration(context, pkg),
                ReaderSummaryKey to SourceValueCodec.encodeSummary(book).toString(),
                ReaderChapterKey to SourceValueCodec.encodeDirectory(SourceDirectory(book.identity, listOf(selected))),
                ReaderNavigationSessionKey to flow.navigationSession,
                ReaderSelectionIdKey to flow.readerSelectionId,
                ReaderOfflineKey to offline,
            ))
            val reader = SourceReaderRouteOwner(flow, state)
            try {
                reader.restore(pkg)
                assertTrue(reader.sourceReady)
                reader.load(offlineOnly = offline)
                assertTrue(reader.sourceReady)
                val doc = checkNotNull(reader.document) { reader.failure?.diagnostic.toString() }
                assertEquals(book.identity, doc.identity.book)
                assertEquals(selected.chapterId, doc.identity.contentId)
                observe(doc, reader.restoredLocator, reader)
            } finally { reader.dispose() }
        }

        suspend fun record(index: Int, offset: Int): ReaderLocator {
            lateinit var locator: ReaderLocator
            mount { doc, restored, reader ->
                val session = ReaderDocumentSession(doc, restored, ReaderPresentation.SCROLL)
                session.navigateToBlock(index, offset)
                locator = session.capture(SOURCE_FLOW_TEST_TIME)
                assertTrue(reader.recordMountedDocument(doc, reader.documentGeneration, locator))
                assertEquals(locator, library.progress(book.identity)?.locator)
            }
            return locator
        }
    }

    protected suspend fun visit(pkg: VerifiedHxpPackage, book: SourceBookSummary, offline: Boolean = false,
        action: suspend Visit.() -> Unit) {
        val start = requests.size
        val visit = Visit(pkg, book, offline)
        val wire = Wire(book.identity, offline)
        val flow = controller { active ->
            val generation = requireNotNull(SourceGatewayFactory.ownerGeneration(context, active))
            val authority = if (active.sourcePolicy == null) "legacy" else SourceGatewayFactory.searchCredentialAuthority(context, active)
            val gateway = SourceGatewayFactory.create(context, active, wire, directActionTokens)
            val sdk = SourceExtensionClient.open(active, gateway, nativeReadLease = { operation, id, chapter ->
                visit.flow.modern.nativeReadLease(active, operation, id, chapter)
            })
            visit.sdk = sdk
            ExtensionSourceFlowSession(sdk, { throw AssertionError("Unexpected browser handoff") },
                authority, SourceGatewayFactory.credentialStorageRevision(context, active),
                durableIdentity = { SourceGatewayFactory.durableOwner(context, active) },
                handoverCurrent = { SourceGatewayFactory.ownerGeneration(context, active) == generation },
                handoverGeneration = generation)
        }
        visit.flow = flow
        flow.isOnlineCheck = { !offline }
        flow.modern.isOnlineCheck = { !offline }
        flow.use {
            flow.open(pkg)
            assertEquals(pkg.packageSha256, flow.operationPackage?.packageSha256)
            val actor = SourceGatewayFactory.durableOwner(context, pkg)
            val owner = SourceSearchStore.digest("${book.identity.sourceId}\u0000owner:$actor").take(24)
            for (dir in listOf(File(context.cacheDir, "cover-$owner"), File(context.noBackupFilesDir, "offline-cover-$owner"))) {
                if (mediaDirectories.add(dir)) withContext(Dispatchers.IO) { dir.deleteRecursively() }
            }
            val network = pkg.manifest.capabilities.network
            val repository = CoverRepositoryFactory.create(context, network.origins, network.maxResponseBytes,
                book.identity.sourceId, pkg.packageSha256, actor, CoverMediaFetcher { url, _ ->
                    requests += url
                    check(!offline && (url == IMAGE || url == ESJ_IMAGE))
                    CoverMediaPayload(illustration, "image/png")
                }, durableOwner = actor)
            try {
                flow.configureCoverRepository(SourceCoverCacheState(repository, book.identity.sourceId, pkg.packageSha256, actor))
                flow.prepareBook(book)
                val detail = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                visit.detail = detail
                try {
                    detail.loadAll(offlineOnly = offline)
                    check(detail.state is SourceBookState.Content) { detail.state.toString() }
                    check(detail.directoryState is SourceBookState.Content) { detail.directoryState.toString() }
                    assertEquals(book.identity, (detail.state as SourceBookState.Content<SourceBookDetail>).value.summary.identity)
                    assertEquals(book.identity, visit.directory.bookIdentity)
                    assertSame(visit.directory, (flow.directoryState as SourceBookState.Content<SourceDirectory>).value)
                    visit.action()
                    if (offline) assertEquals(start, requests.size)
                } finally { detail.dispose() }
            } finally { repository.close() }
        }
    }
}

internal const val IMAGE = "https://pic.777743.xyz/12/1234/10004/1.jpg"
internal const val ESJ_IMAGE = "https://www.esjzone.one/ok.png"
