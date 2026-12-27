/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.feature.book.DetailCacheAction
import org.tsuyomi.feature.book.DetailCacheMode
import org.tsuyomi.feature.book.DetailChapterCachePhase
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException

@RunWith(AndroidJUnit4::class)
internal class DetailCacheSelectionInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    private val chapters = listOf("A", "B", "C", "D").map {
        SourceChapter(it, "第${it}章", "https://www.wenku8.net/novel/2/200/$it.htm")
    }
    private val replace = DetailCacheAction.SetMode(DetailCacheMode.REDOWNLOAD)
    private val ordinary = DetailCacheAction.SetMode(DetailCacheMode.MISSING)
    private val enter = SourceDetailRouteOwner.Command.CACHE_DETAIL.name

    @Test
    fun redownloadLocksIntentAndRetriesOnlyFailedAndCancelledCopies() = runBlocking {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "replace-mixed", "批量缓存")
        val cached = setOf("A", "B", "C")
        val requests = mutableListOf<String>()
        val thirdEntered = CompletableDeferred<Unit>()
        var revision = 1
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, chapters) },
                chapterResult = { chapter, _ ->
                    val id = chapter.chapterId
                    requests += id
                    if (revision == 2 && id == "B") throw SourceException(SourceErrorCode.NETWORK_TIMEOUT,
                        SourceDiagnostic("replace", "chapter", "network-timeout"))
                    if (revision == 2 && id == "C") {
                        thirdEntered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                    ReaderDocument(identity = DocumentIdentity(book.identity, id), title = chapter.title,
                        blocks = listOf(ReaderBlock.Paragraph("p-$id", "$id 正文 $revision")))
                },
            )
        }.use { flow ->
            flow.isOnlineCheck = { true }
            flow.open(pkg)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            owner.loadAll()
            owner.execute(enter)
            owner.handleCacheAction(replace)
            owner.handleCacheAction(DetailCacheAction.ToggleAll(cached))
            owner.handleCacheAction(DetailCacheAction.Start)
            assertTrue(requests.isEmpty())
            owner.handleCacheAction(ordinary)
            owner.handleCacheAction(DetailCacheAction.ToggleAll(cached))
            owner.handleCacheAction(DetailCacheAction.Start)
            assertEquals(cached.toList(), requests)
            assertEquals(cached, owner.cacheState.cachedChapterIds)
            requests.clear()
            owner.handleCacheAction(DetailCacheAction.ToggleAll(cached + "D"))
            assertEquals(setOf("D"), owner.cacheState.selectedChapterIds)
            owner.handleCacheAction(replace)
            assertTrue(owner.cacheState.selectedChapterIds.isEmpty())
            owner.handleCacheAction(DetailCacheAction.Toggle("B"))
            owner.handleCacheAction(DetailCacheAction.ToggleAll(setOf("A", "D", "outside")))
            assertEquals(setOf("A", "B"), owner.cacheState.selectedChapterIds)
            owner.handleCacheAction(DetailCacheAction.ToggleAll(setOf("A")))
            owner.refreshCachedChapterStatuses()
            assertEquals(setOf("B"), owner.cacheState.selectedChapterIds)
            owner.handleCacheAction(DetailCacheAction.ToggleAll(cached))
            assertTrue(requests.isEmpty())
            // Inventory waits for every book write; the replacement only waits for its own chapter.
            val pending = CompletableDeferred<Unit>()
            NormalizedSourceStore(context).registerInFlightWrite(
                NormalizedSourceStore.documentWriteTag(book.identity, "D"), pending, book.identity.storageKey,
            )
            val oldScan = async(start = CoroutineStart.UNDISPATCHED) { owner.refreshCachedChapterStatuses() }
            revision = 2
            val batch = async { owner.handleCacheAction(DetailCacheAction.Start) }
            try {
                withTimeout(15_000) { thirdEntered.await() }
            } finally {
                pending.complete(Unit)
            }
            oldScan.await()
            assertEquals(DetailChapterCachePhase.FAILED, owner.cacheState.chapters["B"])
            assertEquals(DetailChapterCachePhase.CACHING, owner.cacheState.chapters["C"])
            owner.execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name)
            assertTrue(owner.cacheState.working)
            owner.handleCacheAction(ordinary)
            owner.handleCacheAction(DetailCacheAction.Toggle("C"))
            owner.handleCacheAction(DetailCacheAction.Close)
            owner.handleCacheAction(DetailCacheAction.Start)
            assertEquals(DetailCacheMode.REDOWNLOAD, owner.cacheState.mode)
            assertEquals(1, owner.cacheState.remaining)
            assertEquals(setOf("B", "C"), owner.cacheState.selectedChapterIds)
            owner.handleCacheAction(DetailCacheAction.Cancel)
            batch.join()
            assertTrue(batch.isCancelled)
            owner.refreshCachedChapterStatuses()
            assertEquals(cached.toList(), requests)
            assertEquals(cached, owner.cacheState.cachedChapterIds)
            assertEquals(DetailChapterCachePhase.CACHED, owner.cacheState.chapters["A"])
            assertEquals(DetailChapterCachePhase.FAILED, owner.cacheState.chapters["B"])
            assertEquals(DetailChapterCachePhase.CANCELLED, owner.cacheState.chapters["C"])
            for (chapter in chapters.take(3)) {
                val expected = if (chapter.chapterId == "A") 2 else 1
                val document = flow.requestChapter(book, chapter, offlineOnly = true).document
                assertEquals(listOf(ReaderBlock.Paragraph("p-${chapter.chapterId}", "${chapter.chapterId} 正文 $expected")), document?.blocks)
            }
            owner.handleCacheAction(ordinary)
            assertEquals(setOf("D"), owner.cacheState.selectedChapterIds)
            owner.handleCacheAction(replace)
            revision = 3
            owner.handleCacheAction(DetailCacheAction.Start)
            assertEquals(listOf("A", "B", "C", "B", "C"), requests)
            assertTrue(owner.cacheState.selectedChapterIds.isEmpty())
            owner.handleCacheAction(DetailCacheAction.Toggle("A"))
            owner.handleCacheAction(DetailCacheAction.Close)
            owner.execute(enter)
            assertEquals(DetailCacheMode.MISSING, owner.cacheState.mode)
            assertTrue(owner.cacheState.selectedChapterIds.isEmpty())
            owner.handleCacheAction(replace)
            assertTrue(owner.cacheState.selectedChapterIds.isEmpty())
            owner.handleCacheAction(DetailCacheAction.Close)
            owner.loadAll(offlineOnly = true)
            owner.execute(enter)
            owner.handleCacheAction(replace)
            owner.handleCacheAction(DetailCacheAction.Toggle("A"))
            owner.handleCacheAction(DetailCacheAction.Start)
            assertEquals(DetailChapterCachePhase.FAILED, owner.cacheState.chapters["A"])
            assertEquals(cached, owner.cacheState.cachedChapterIds)
            assertEquals(setOf("A"), owner.cacheState.selectedChapterIds)
            assertEquals(listOf("A", "B", "C", "B", "C"), requests)
        }
        controller { FakeSession() }.use { reopened ->
            reopened.open(pkg)
            reopened.prepareBook(book)
            for (row in chapters.take(3)) {
                val edition = if (row.chapterId == "A") 2 else 3
                val saved = reopened.requestChapter(book, row, offlineOnly = true).document
                assertEquals(listOf(ReaderBlock.Paragraph("p-${row.chapterId}", "${row.chapterId} 正文 $edition")), saved?.blocks)
            }
        }
    }

    @Test
    fun reenablingDuringFirstReplacementDoesNotAuthorizeQueuedChapter() = runBlocking {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "replace-revision", "批量权限")
        val reads = mutableListOf<String>()
        controller {
            FakeSession(directoryResult = { SourceDirectory(book.identity, chapters.take(2)) }, chapterResult = { chapter, _ ->
                reads += chapter.chapterId
                if (reads.size == 3) {
                    library.setSourceEnabled(book.identity.sourceId, false)
                    library.setSourceEnabled(book.identity.sourceId, true)
                }
                ReaderDocument(identity = DocumentIdentity(book.identity, chapter.chapterId), title = chapter.title,
                    blocks = listOf(ReaderBlock.Paragraph("p", "正文 ${reads.size}")))
            })
        }.use { flow ->
            flow.isOnlineCheck = { true }
            flow.open(pkg)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            owner.loadAll()
            owner.execute(enter)
            val all = DetailCacheAction.ToggleAll(setOf("A", "B"))
            owner.handleCacheAction(all)
            owner.handleCacheAction(DetailCacheAction.Start)
            owner.handleCacheAction(replace)
            owner.handleCacheAction(all)
            owner.handleCacheAction(DetailCacheAction.Start)
            assertEquals(listOf("A", "B", "A"), reads)
            assertEquals(setOf("A", "B"), owner.cacheState.selectedChapterIds)
            assertEquals(DetailChapterCachePhase.CANCELLED, owner.cacheState.chapters["B"])
            for ((i, chapter) in chapters.take(2).withIndex()) {
                val old = flow.requestChapter(book, chapter, offlineOnly = true).document
                assertEquals(listOf(ReaderBlock.Paragraph("p", "正文 ${i + 1}")), old?.blocks)
            }
        }
    }

    @Test
    fun sameBookDirectoryReplacementRetiresSuspendedBatchAndQueuedIds() = runBlocking {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "replace-directory", "目录换代")
        val entered = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        var directory = SourceDirectory(book.identity, chapters.take(2))
        var replacing = false
        controller {
            FakeSession(
                directoryResult = { directory },
                chapterResult = { chapter, _ ->
                    requests += chapter.chapterId
                    if (replacing) {
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                    ReaderDocument(identity = DocumentIdentity(book.identity, chapter.chapterId), title = chapter.title,
                        blocks = listOf(ReaderBlock.Paragraph("p", "旧正文")))
                },
            )
        }.use { flow ->
            flow.isOnlineCheck = { true }
            flow.open(pkg)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            owner.loadAll()
            owner.execute(enter)
            val all = DetailCacheAction.ToggleAll(setOf("A", "B"))
            owner.handleCacheAction(all)
            owner.handleCacheAction(DetailCacheAction.Start)
            owner.handleCacheAction(all)
            assertTrue(owner.cacheState.selectedChapterIds.isEmpty())
            owner.handleCacheAction(replace)
            owner.handleCacheAction(all)
            replacing = true
            val batch = async { owner.handleCacheAction(DetailCacheAction.Start) }
            withTimeout(15_000) { entered.await() }
            directory = SourceDirectory(book.identity, listOf(chapters[2], chapters[1]))
            owner.loadDirectory(manualRefresh = true)
            assertFalse(owner.cacheState.selecting)
            withTimeout(15_000) { batch.join() }
            assertTrue(batch.isCancelled)
            owner.handleCacheAction(DetailCacheAction.Start)
            owner.execute(enter)
            assertEquals(setOf("B"), owner.cacheState.cachedChapterIds)
            assertTrue(owner.cacheState.selectedChapterIds.isEmpty())
            assertEquals(listOf("A", "B", "A"), requests)
        }
    }
}
