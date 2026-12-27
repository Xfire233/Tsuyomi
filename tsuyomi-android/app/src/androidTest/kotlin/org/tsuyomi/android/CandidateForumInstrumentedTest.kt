/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.feature.reader.ForumReaderAction
import org.tsuyomi.reader.engine.ForumCacheWriteFence
import org.tsuyomi.reader.engine.ForumReaderController
import org.tsuyomi.reader.engine.ForumReadingUnit
import org.tsuyomi.reader.engine.ReaderDocumentSession
import org.tsuyomi.reader.engine.ReaderPresentation
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

@RunWith(AndroidJUnit4::class)
internal class CandidateForumInstrumentedTest : CandidateReadingFixture() {
    @Test fun escapedThreadResumesFromStoredPhysicalPage() = journey("B044", "551099")
    @Test fun literalThreadResumesFromStoredPhysicalPage() = journey("B045", "551099")
    @Test fun longPhysicalPageResumesWithoutFetchingTail() = journey("B047", "86420")
    @Test fun inertLinksDoNotTurnAPhysicalDirectoryIntoAuthorChapters() = journey("inert", "86420")

    @Test fun ordinaryFillRepairsAnOrphanAndIncompatibleMediaWithoutRetiringTheReader() = runBlocking(Dispatchers.Main) {
        val pkg = install("yamibo")
        val summary = SourceBookSummary(BookIdentity.Remote("org.tsuyomi.yamibo", "86420"), "Sample", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
        body = "B047"
        visit(pkg, summary) {
            val source = flow.captureForumSource(pkg, book.identity)
            try {
                val store = flow.forumStore(source, media, book.canonicalUrl)
                val lease = requireNotNull(store.readInitialLease())
                val opening = requireNotNull(store.readPage(lease, 1))
                val oldOperation = source.captureOperation()
                val records = NormalizedSourceStore(context)
                val initial = ForumCacheCodec.initialKey(lease.book, lease.sourceFingerprint)
                assertTrue(records.mediaClaims().delete("forum/$initial.json"))
                assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, directory = directory))
                assertEquals(lease, store.readInitialLease())
                assertEquals(opening, store.readPage(lease, 1))
                val oldFence = ForumCacheWriteFence(lease, 1, 0, {}, { it() }, oldOperation) { true }
                val incompatible = opening.copy(postPresentation = listOf(ForumPostPresentation("9001",
                    "https://ungranted.invalid/avatar.jpg", null, MediaPurpose.SOURCE_AUTHENTICATED)))
                val stale = runCatching { store.writePage(lease, incompatible, oldFence) }
                assertTrue(stale.exceptionOrNull() is kotlinx.coroutines.CancellationException)
                assertEquals(opening, store.readPage(lease, 1))
                records.writeForumRecord(ForumCacheCodec.key(lease, "post-index"), "{}".encodeToByteArray()) { it() }
                assertNull(store.readPostPage(lease, "9001"))
                val reader = ForumReaderController(lease, source, store, {})
                try {
                    val acquisition = source.captureOperation()
                    reader.loadInitial(opening, acquisition)
                    assertNull(reader.state.failure)
                    assertEquals(1, store.readPostPage(lease, "9001"))
                } finally { reader.close() }
                records.writeForumRecord(ForumCacheCodec.key(lease, "page:1"),
                    ForumCacheCodec.page(lease, incompatible).toString().encodeToByteArray()) { it() }
                assertTrue(flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)).isEmpty())
                assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, directory = directory))
                assertEquals(opening, store.readPage(lease, 1))
            } finally { source.close() }
        }
        visit(reopen(pkg), summary, offline = true) { readPage(null) }
    }

    @Test fun ordinaryFillCannotReplaceAnUnreadableDependency() = runBlocking(Dispatchers.Main) {
        val pkg = install("yamibo")
        val summary = SourceBookSummary(BookIdentity.Remote("org.tsuyomi.yamibo", "86420"), "Sample", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
        body = "B047"
        visit(pkg, summary) {
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, directory = directory))
            val source = flow.captureForumSource(pkg, book.identity)
            try {
                val store = flow.forumStore(source, media, book.canonicalUrl)
                val lease = requireNotNull(store.readInitialLease())
                val page = requireNotNull(store.readPage(lease, 1))
                val end = requireNotNull(store.readBoundary(lease))
                val route = requireNotNull(page.navigation.canonical(1))
                val fence = ForumCacheWriteFence(lease, 1, 0, {}, { it() }) { true }
                val initial = ForumCacheCodec.initialKey(lease.book, lease.sourceFingerprint)
                val first = ForumCacheCodec.key(lease, "page:1")
                val boundary = ForumCacheCodec.key(lease, "story-boundary")
                for (key in listOf(first, initial, boundary)) {
                    // A concurrent fill prepared its candidate before another writer supplied the dependency.
                    val staged = store.replacement(refresh = false, saved = null)
                    if (key == boundary) staged.writeBoundary(lease, end.copy(endPid = "9020"), fence)
                    else staged.writePage(lease, if (key == first) page.copy(document = page.document.copy(title = "Other")) else page, fence)
                    val file = java.io.File(context.noBackupFilesDir, "normalized-source-content/forum/$key.json")
                    assertTrue(file.setReadable(false, false))
                    try {
                        assertFalse(file.canRead())
                        val failure = runCatching { staged.publishPhysicalReplacement(lease, route, fence) { } }.exceptionOrNull()
                        assertTrue("unreadable $key was published: $failure", failure is java.io.IOException)
                    } finally { assertTrue(file.setReadable(true)) }
                    assertEquals(lease, store.readInitialLease())
                    assertEquals(page, store.readPage(lease, 1))
                    assertEquals(end, store.readBoundary(lease))
                }
            } finally { source.close() }
        }
        visit(reopen(pkg), summary, offline = true) { readPage(null) }
    }

    @Test fun v3InventoryAndReaderReopenCompatibleV2PageWithoutTransport() = runBlocking(Dispatchers.Main) {
        val pkg = install("yamibo")
        val summary = SourceBookSummary(BookIdentity.Remote("org.tsuyomi.yamibo", "86420"), "Sample", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
        body = "B047"
        lateinit var expected: ReaderDocument
        visit(pkg, summary) {
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, directory = directory))
            val source = flow.captureForumSource(pkg, book.identity)
            try {
                val store = flow.forumStore(source, media, book.canonicalUrl)
                val lease = requireNotNull(store.readInitialLease())
                assertEquals(3, lease.verifierVersion)
                val old = lease.copy(verifierVersion = 2, packageRevision = "previous")
                val page = requireNotNull(store.readPage(lease, 1)).copy(postOrder = null)
                expected = page.document
                val end = requireNotNull(store.readBoundary(lease)).copy(lease = old)
                val records = NormalizedSourceStore(context)
                for ((suffix, value) in mapOf("page:1" to ForumCacheCodec.page(old, page),
                    "story-boundary" to ForumCacheCodec.boundary(end))) {
                    records.writeForumRecord(ForumCacheCodec.key(old, suffix), value.toString().encodeToByteArray()) { it() }
                    assertTrue(records.mediaClaims().delete("forum/${ForumCacheCodec.key(lease, suffix)}.json"))
                }
                records.writeForumRecord(ForumCacheCodec.initialKey(old.book, old.sourceFingerprint),
                    ForumCacheCodec.lease(old).toString().encodeToByteArray()) { it() }
            } finally { source.close() }
        }
        visit(reopen(pkg), summary, offline = true) {
            assertEquals(setOf(chapter.chapterId), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)))
            val source = flow.captureForumSource(pkg, book.identity)
            try {
                val store = flow.forumStore(source, media, book.canonicalUrl)
                val lease = requireNotNull(store.readInitialLease())
                assertEquals(3, lease.verifierVersion)
                assertEquals(expected, store.readPage(lease, 1)?.document)
            } finally { source.close() }
            readPage(null, legacy = true)
        }
    }

    @Test fun explicitEndCannotStrandSavedTranslatorChapter() = runBlocking(Dispatchers.Main) {
        val pkg = install("yamibo")
        val summary = SourceBookSummary(BookIdentity.Remote("org.tsuyomi.yamibo", "86420"), "Sample", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
        body = "B047"
        visit(pkg, summary) {
            val source = flow.captureForumSource(pkg, book.identity)
            try {
                val store = flow.forumStore(source, media, book.canonicalUrl)
                val lease = requireNotNull(store.readInitialLease())
                val first = requireNotNull(store.readPage(lease, 1))
                val routes = (1..3).map { ForumNavigationEntry("p$it", "Page $it", "thread-86420-page-$it", it, it - 1, ForumSelectionRole.CANONICAL) }
                val fence = ForumCacheWriteFence(lease, 1, 0, {}, { it() }) { true }
                val pages = routes.map { route ->
                    val n = route.physicalPage
                    val pid = "900$n"
                    val post = ReaderBlock.Post(pid, pid, if (n == 3) "translator" else lease.ownerId,
                        blocks = listOf(ReaderBlock.Paragraph("body-$n", "Page $n")))
                    first.copy(physicalPage = n, nextPhysicalPage = (n + 1).takeIf { n < 3 }, threadEnd = n == 3,
                        navigation = first.navigation.copy(catalogueEntries = routes), postOrder = listOf(pid),
                        document = first.document.copy(identity = first.document.identity.copy(contentId = route.contentId),
                            blocks = listOf(post), anchors = emptyMap()), postPresentation = emptyList(), catalogueSource = null,
                        catalogueBoundariesAvailable = true, candidates = if (n == 1) listOf(
                            ForumCatalogueCandidate("joint", "Joint", "9003", pid, 0)) else emptyList())
                }
                for (page in pages) store.writePage(lease, page, fence)
                val end = ForumStoryBoundary(lease, "9002", 2, ForumStoryBoundaryKind.LAST_OWNER)
                store.writeBoundary(lease, end, fence)
                val reader = ForumReaderController(lease, source, store, {})
                try {
                    reader.loadPhysical(physicalPage = 1, offlineOnly = true)
                    reader.discoverInitialCatalogue()
                    reader.cacheOwnerChapter("joint")
                    assertEquals(setOf("joint"), reader.state.cachedOwnerEntries)
                } finally { reader.close() }
                val staged = store.replacement(refresh = true, saved = null)
                staged.writePage(lease, pages[0], fence)
                staged.writePage(lease, pages[1], fence)
                staged.writeBoundary(lease, end.copy(kind = ForumStoryBoundaryKind.EXPLICIT_END), fence)
                val failure = runCatching { staged.publishPhysicalReplacement(lease, routes[1], fence) { } }.exceptionOrNull()
                assertTrue(failure is java.io.IOException)
                val offline = ForumReaderController(lease, source, store, {})
                try {
                    offline.restoreCatalogue()
                    offline.selectOwner("joint", offlineOnly = true)
                    assertNull(offline.state.failure)
                    val chapter = (offline.state.unit as ForumReadingUnit.OwnerChapter).span
                    assertEquals(listOf("9003"), chapter.orderedOwnerPids)
                    assertEquals(listOf(3), chapter.dependencies.map { it.physicalPage })
                } finally { offline.close() }
            } finally { source.close() }
        }
    }

    @Test fun updatedLastOwnerOnSelectedPageReopensWithNewBoundary() = runBlocking(Dispatchers.Main) {
        val pkg = install("yamibo")
        val summary = SourceBookSummary(BookIdentity.Remote("org.tsuyomi.yamibo", "86420"), "Sample", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=86420")
        suspend fun Visit.checkEnd(pid: String) {
            val source = flow.captureForumSource(pkg, book.identity)
            try {
                val store = flow.forumStore(source, media, book.canonicalUrl)
                val lease = requireNotNull(store.readInitialLease())
                assertEquals(pid, store.readBoundary(lease)?.endPid)
                val posts = requireNotNull(store.readPage(lease, 1)).document.blocks.filterIsInstance<ReaderBlock.Post>()
                assertEquals(pid, posts.last { it.authorId == lease.ownerId }.postId)
            } finally { source.close() }
        }
        body = "B047"
        visit(pkg, summary) {
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, directory = directory))
            checkEnd("9001")
            body = "advanced"
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, redownload = true, directory = directory))
        }
        visit(reopen(pkg), summary, offline = true) {
            checkEnd("9020")
            assertEquals(setOf(chapter.chapterId), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)))
        }
    }

    private fun journey(sample: String, tid: String) = runBlocking(Dispatchers.Main) {
        val pkg = install("yamibo")
        body = sample
        val summary = SourceBookSummary(BookIdentity.Remote("org.tsuyomi.yamibo", tid), "Sample", null, null,
            "https://bbs.yamibo.com/forum.php?mod=viewthread&tid=$tid")
        lateinit var saved: ReaderLocator
        visit(pkg, summary) {
            assertEquals(SourceDirectoryUnit.PAGE, directory.unit)
            assertEquals(if (tid == "86420") 1 else 5, directory.chapters.size)
            assertEquals("thread-$tid-page-1", chapter.chapterId)
            assertTrue(requests.any { it.contains("module=viewthread") })
            val before = requests.size
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, directory = directory))
            val replacement = requests.size
            assertTrue(replacement > before)
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, completedMedia = null,
                redownload = true, directory = directory))
            val fresh = requests.drop(replacement)
            assertTrue(fresh.any { "module=viewthread" in it && "authorid=" !in it })
            assertTrue(fresh.any { "authorid=" in it })
            assertNull(library.progress(book.identity))
            saved = readPage(null)
        }
        visit(reopen(pkg), summary, offline = true) {
            assertEquals(saved, library.progress(book.identity)?.locator)
            readPage(saved)
        }
    }

    private suspend fun Visit.readPage(previous: ReaderLocator?, legacy: Boolean = false): ReaderLocator {
        val source = flow.captureForumSource(pkg, book.identity)
        try {
            val store = flow.forumStore(source, media, book.canonicalUrl)
            val lease = requireNotNull(store.readInitialLease())
            val page = requireNotNull(store.readPage(lease, 1))
            assertEquals(book.identity.remoteBookId, page.threadId)
            assertEquals(chapter.chapterId, page.document.identity.contentId)
            val firstPid = if (page.threadId == "86420") 9001 else 2001
            val ids = List(20) { (firstPid + it).toString() }
            if (legacy) assertNull(page.postOrder) else assertEquals(ids, page.postOrder)
            assertEquals(ids, page.document.blocks.map { (it as ReaderBlock.Post).postId })
            val expected = index.getJSONArray(body)
            page.document.blocks.forEachIndexed { i, block ->
                val parts = (block as ReaderBlock.Post).blocks
                if (page.threadId == "86420") assertEquals(10, parts.size)
                val text = parts.joinToString("") { (it as ReaderBlock.Paragraph).text }
                assertEquals("PID ${block.postId}", expected.getString(i), sha(text.encodeToByteArray()))
            }
            assertEquals(if (page.threadId == "86420") "9001" else "2020", requireNotNull(store.readBoundary(lease)).endPid)
        } finally { source.close() }

        val models = ViewModelStore()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val nav = NavHostController(context).apply {
            setLifecycleOwner(owner)
            setViewModelStore(models)
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = Routes.Detail) {
                composable(Routes.Detail) {}
                composable(Routes.Reader) {}
            }
        }
        try {
            openForumReader(nav, flow, pkg, book, if (previous == null) chapter.chapterId else null)
            val reader = forumReaderRouteOwner(requireNotNull(nav.currentBackStackEntry), flow)
            try {
                reader.bindMedia(media)
                reader.start(pkg, offline = offline)
                val state = checkNotNull(reader.state) { reader.failure?.diagnostic.toString() }
                assertNull(state.failure)
                assertFalse(state.rootOnly)
                assertEquals(1, (state.unit as ForumReadingUnit.Physical).page)
                val doc = requireNotNull(state.document)
                val session = ReaderDocumentSession(doc, state.locator, ReaderPresentation.SCROLL)
                if (previous != null) {
                    assertEquals(previous.blockId, session.position.locator.blockId)
                    assertEquals(previous.characterOffset, session.position.characterOffset)
                    assertEquals(LocatorPrecision.EXACT, session.position.precision)
                    return previous
                }
                val target = if (book.identity.remoteBookId == "86420") "9001" else "2019"
                val row = doc.blocks.indexOfFirst { (it as ReaderBlock.Post).postId == target }
                assertTrue(row >= 0)
                session.navigateToBlock(row, 37)
                val saved = session.capture(SOURCE_FLOW_TEST_TIME)
                assertEquals(target, saved.blockId)
                assertEquals(37, saved.characterOffset)
                coroutineScope {
                    reader.dispatch(this, ForumReaderAction.ObservedLocator(state.documentGeneration, doc, saved, LocatorPrecision.EXACT))
                }
                assertTrue(reader.saveProgress(saved, LocatorPrecision.EXACT, state.documentGeneration))
                return saved
            } finally { reader.release() }
        } finally { models.clear() }
    }
}
