/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.feature.book.DetailCacheAction
import org.tsuyomi.feature.book.DetailCacheMode
import org.tsuyomi.feature.book.DetailChapterCachePhase
import org.tsuyomi.reader.engine.ReaderDocumentSession
import org.tsuyomi.reader.engine.ReaderPresentation
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

@RunWith(AndroidJUnit4::class)
internal class CandidateChapterInstrumentedTest : CandidateReadingFixture() {
    private val wenku = SourceBookSummary(BookIdentity.Remote("org.tsuyomi.wenku8", "1234"), "雾港纪事", null, null,
        "https://www.wenku8.net/book/1234.htm")
    private val esj = SourceBookSummary(BookIdentity.Remote("org.tsuyomi.esjzone", "24680"), "受控航线", null, null,
        "https://www.esjzone.one/detail/24680.html")
    private val original = listOf("甲段独立文字", IMAGE, "丁段独立文字")
    private val repaired = listOf("甲段独立文字", "乙段前半文字", IMAGE, "丙段后半文字", "丁段独立文字")

    private fun ReaderDocument.content() = blocks.map {
        when (it) {
            is ReaderBlock.Paragraph -> it.text
            is ReaderBlock.Image -> (it.resource as ReaderResourceRef.RemoteHttps).url
            else -> error("Unexpected ${it.blockId}")
        }
    }

    private fun assertRestored(document: ReaderDocument, expected: ReaderLocator, restored: ReaderLocator?) {
        assertEquals(expected, restored)
        val position = ReaderDocumentSession(document, restored, ReaderPresentation.SCROLL).position
        assertEquals(LocatorPrecision.EXACT, position.precision)
        assertEquals(expected.blockId, position.locator.blockId)
        assertEquals(expected.characterOffset, position.locator.characterOffset)
    }

    private suspend fun Visit.download(replace: Boolean = false) {
        assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter, completedMedia = null,
            redownload = replace, directory = directory))
    }

    private suspend fun longChapter(source: String, summary: SourceBookSummary, sample: String, n: Int, k: Int) {
        val pkg = install(source)
        body = sample
        lateinit var saved: ReaderLocator
        visit(pkg, summary) {
            if (summary == esj) {
                assertEquals(2_000, directory.chapters.size)
                directory.chapters.forEachIndexed { i, c -> assertEquals(if (i == 0) "91" else (100000 + i).toString(), c.chapterId) }
            }
            download()
            saved = record(k - 1, 17)
            assertEquals(1, requests.count { it == chapter.url })
        }
        visit(reopen(pkg), summary, offline = true) {
            mount { doc, restored, _ ->
                assertEquals(k, doc.blocks.size)
                doc.blocks.forEachIndexed { i, block ->
                    assertEquals("文".repeat(n / k + if (i < n % k) 1 else 0), (block as ReaderBlock.Paragraph).text)
                }
                if (summary == esj) assertTrue(doc.identity.revision?.startsWith("sha256:") == true)
                assertRestored(doc, saved, restored)
            }
        }
    }

    @Test fun esjLargeDirectoryAndV2ChapterResumeOffline() = runBlocking(Dispatchers.Main) {
        longChapter("esjzone", esj, "A028", 229459, 256)
    }

    @Test fun esjDeniedReplacementKeepsOfflineProseAndIllustration() = runBlocking(Dispatchers.Main) {
        val pkg = install("esjzone")
        body = "esj-image"
        visit(pkg, esj) {
            download()
            body = "esj-denied"
            assertEquals(ChapterCacheResult.FAILED, flow.cacheChapter(book, chapter, redownload = true, directory = directory))
            assertEquals(2, requests.count { it == chapter.url })
        }
        visit(reopen(pkg), esj, offline = true) {
            assertEquals(setOf(chapter.chapterId), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)))
            mount { doc, _, _ -> assertEquals(listOf("甲乙", ESJ_IMAGE, "丙"), doc.content()) }
        }
    }

    @Test fun esjReplacementAcquiresNewIllustrationAndSkipsInvalidDimensions() = runBlocking(Dispatchers.Main) {
        val pkg = install("esjzone")
        body = "A028"
        visit(pkg, esj) {
            download()
            body = "esj-image"
            download(replace = true)
            assertEquals(2, requests.count { it == chapter.url })
            assertEquals(1, requests.count { it == ESJ_IMAGE })
        }
        visit(reopen(pkg), esj, offline = true) {
            assertEquals(setOf(chapter.chapterId), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)))
            mount { doc, _, _ -> assertEquals(listOf("甲乙", ESJ_IMAGE, "丙"), doc.content()) }
        }
    }

    @Test fun wenkuLongChapterResumesOffline() = runBlocking(Dispatchers.Main) {
        longChapter("wenku8", wenku, "C030", 207376, 8)
    }

    private suspend fun paragraphLimit(source: String, summary: SourceBookSummary, limit: Int) {
        visit(install(source), summary) {
            body = (limit + 1).toString()
            val failure = requireNotNull(flow.requestChapter(book, chapter).failure)
            assertEquals(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, failure.code)
            assertEquals("chapter-classify", failure.diagnostic.stage)
            body = limit.toString()
            download()
            mount { doc, _, _ -> assertEquals(listOf("𠀀".repeat(limit)), doc.content()) }
            assertEquals(2, requests.count { it == chapter.url })
        }
    }

    @Test fun wenkuSingleParagraphCodePointLimit() = runBlocking(Dispatchers.Main) {
        paragraphLimit("wenku8", wenku, 65_536)
    }

    @Test fun esjNegotiatedV2ParagraphCodePointLimit() = runBlocking(Dispatchers.Main) {
        paragraphLimit("esjzone", esj, 200_000)
    }

    @Test fun rejectedHttp200ThenOrdinaryDownloadRecoversOneCharacter() = recover(Recovery.DOWNLOAD)
    @Test fun upgradedClassifierRejectsExistingHttpRecordThenOrdinaryDownloadRecovers() = recover(Recovery.DOWNLOAD, true)
    @Test fun rejectedHttp200ThenReenterFromDetail() = recover(Recovery.REENTER)
    @Test fun rejectedUpgradeHitThenReenterFromDetail() = recover(Recovery.REENTER, true)
    @Test fun rejectedHttp200ThenRetryPreviousChapterAtEnd() = recover(Recovery.RETRY)
    @Test fun rejectedUpgradeHitThenRetryPreviousChapterAtEnd() = recover(Recovery.RETRY, true)

    private enum class Recovery { DOWNLOAD, REENTER, RETRY }

    private fun recover(action: Recovery, upgrade: Boolean = false) = runBlocking(Dispatchers.Main) {
        if (upgrade) {
            // Leave the old HTTP record, not a published Reader document, across upgrade.
            body = "65537"
            visit(install("previous"), wenku) {
                val provisional = flow.requestChapter(book, chapter, deferPersistToPublish = true)
                assertEquals(listOf("𠀀".repeat(65_537)), requireNotNull(provisional.document).content())
                assertEquals(1, requests.count { it == chapter.url })
            }
        }
        body = if (upgrade) "F012" else "F011"
        val pkg = install("wenku8")
        visit(pkg, wenku) {
            val origin = directory.chapters.last()
            mount(origin) { mounted, _, reader ->
                reader.requestAdjacent(chapter.chapterId, end = true)
                val failure = requireNotNull(reader.failure)
                assertEquals(if (upgrade) SourceErrorCode.MALFORMED_SOURCE_RESPONSE else SourceErrorCode.EMPTY_SOURCE_RESPONSE,
                    failure.code)
                assertEquals("chapter-classify", failure.diagnostic.stage)
                if (!upgrade) assertEquals("empty-content", failure.diagnostic.safeCode)
                assertSame(mounted, reader.document)
                assertEquals(chapter, reader.pendingChapter)
                assertEquals(origin, flow.selectedChapter)
                assertEquals(1, requests.count { it == chapter.url })
                body = "F012"
                if (action == Recovery.RETRY) {
                    reader.restore(pkg)
                    assertTrue(reader.sourceReady)
                    reader.retryLoad()
                    assertTrue(reader.sourceReady)
                    assertNull(reader.failure)
                    assertNull(reader.pendingChapter)
                    assertEquals(chapter, reader.currentChapter)
                    assertEquals(listOf("文"), requireNotNull(reader.document).content())
                    assertEquals(1, requireNotNull(reader.restoredLocator).characterOffset)
                }
            }
            when (action) {
                Recovery.REENTER -> mount { doc, _, _ -> assertEquals(listOf("文"), doc.content()) }
                Recovery.DOWNLOAD -> {
                    detail.execute(SourceDetailRouteOwner.Command.CACHE_DETAIL.name)
                    detail.handleCacheAction(DetailCacheAction.Toggle(chapter.chapterId))
                    assertEquals(setOf(chapter.chapterId), detail.cacheState.selectedChapterIds)
                    detail.handleCacheAction(DetailCacheAction.Start)
                    assertEquals(DetailChapterCachePhase.CACHED, detail.cacheState.chapters[chapter.chapterId])
                }
                Recovery.RETRY -> assertEquals(chapter, flow.selectedChapter)
            }
            assertEquals(2, requests.count { it == chapter.url })
        }
        if (action == Recovery.DOWNLOAD) visit(reopen(pkg), wenku, offline = true) {
            mount { doc, _, _ -> assertEquals(listOf("文"), doc.content()) }
        }
    }

    @Test fun oldOpaqueRuntimeFailureStaysTypedUntilFreshReaderRequest() = runBlocking(Dispatchers.Main) {
        body = "opaque"
        visit(install("previous"), wenku) {
            flow.prepareChapter(chapter)
            val failure = requireNotNull(flow.requestChapter().failure)
            assertEquals(SourceErrorCode.EXTENSION_RUNTIME_FAILURE, failure.code)
            assertEquals("chapter-parse", failure.diagnostic.stage)
            assertEquals("js_exception", failure.diagnostic.safeCode)
            body = "unselected"
            val replay = requireNotNull(flow.requestChapter().failure)
            assertEquals(failure.code, replay.code)
            assertEquals(1, requests.count { it == chapter.url })
            val recovered = flow.requestChapter(refresh = true)
            assertEquals("旧船票背面的墨迹已经晕开，只留下返航日期。", requireNotNull(recovered.document).content().first())
            assertEquals(2, requests.count { it == chapter.url })
        }
    }

    @Test fun wenkuUpgradeOnlySelectedChapterReplacesVerifiedOldCopyAndHttpHit() = runBlocking(Dispatchers.Main) {
        val old = install("previous")
        lateinit var saved: ReaderLocator
        lateinit var untouched: ReaderDocument
        visit(old, wenku) {
            download()
            val second = directory.chapters.last()
            assertEquals("10002", second.chapterId)
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, second, directory = directory))
            untouched = requireNotNull(flow.requestChapter(book, second, offlineOnly = true).document)
            assertEquals(original, sdk.chapter(chapter, "1234", offlineOnly = true).content())
            saved = record(0, 2)
            assertTrue(flow.toggleBookmark(saved))
            assertEquals(1, requests.count { it == chapter.url })
            assertEquals(1, requests.count { it == IMAGE })
        }
        val before = requests.size
        val current = install("wenku8")
        assertEquals(old.publisherFingerprint, current.publisherFingerprint)
        assertNotEquals(old.packageSha256, current.packageSha256)
        assertEquals(before, requests.size)
        visit(current, wenku) {
            val urls = directory.chapters.map { it.url }
            // This read uses only the original HTTP record. It must not repair the normalized copy.
            assertEquals(repaired, sdk.chapter(chapter, "1234", offlineOnly = true).content())
            assertEquals(original, requireNotNull(flow.requestChapter(book, chapter, offlineOnly = true).document).content())
            val history = library.readerHistoryEntries()
            val completed = library.completedChapterIds(book.identity)
            detail.execute(SourceDetailRouteOwner.Command.CACHE_DETAIL.name)
            val ids = directory.chapters.mapTo(linkedSetOf()) { it.chapterId }
            assertEquals(ids, detail.cacheState.cachedChapterIds)
            detail.handleCacheAction(DetailCacheAction.ToggleAll(ids))
            assertTrue(detail.cacheState.selectedChapterIds.isEmpty())
            detail.handleCacheAction(DetailCacheAction.SetMode(DetailCacheMode.REDOWNLOAD))
            detail.handleCacheAction(DetailCacheAction.Toggle(chapter.chapterId))
            assertEquals(setOf(chapter.chapterId), detail.cacheState.selectedChapterIds)
            assertTrue(requests.drop(before).none { it in urls || it == IMAGE })
            detail.handleCacheAction(DetailCacheAction.Start)
            assertEquals(DetailChapterCachePhase.CACHED, detail.cacheState.chapters[chapter.chapterId])
            assertTrue(detail.cacheState.selectedChapterIds.isEmpty())
            assertEquals(listOf(chapter.url), requests.drop(before).filter { it in urls })
            assertEquals(history, library.readerHistoryEntries())
            assertEquals(completed, library.completedChapterIds(book.identity))
            assertEquals(saved, library.progress(book.identity)?.locator)
            assertEquals(listOf(saved), flow.bookmarks(book.identity))
        }
        visit(reopen(current), wenku, offline = true) {
            assertEquals(untouched, flow.requestChapter(book, directory.chapters.last(), offlineOnly = true).document)
            assertEquals(listOf(saved), flow.bookmarks(book.identity))
            mount { doc, restored, _ ->
                assertEquals(repaired, doc.content())
                assertRestored(doc, saved, restored)
                val request = sourceReaderImageRequest(doc.blocks[2] as ReaderBlock.Image, doc, chapter,
                    pkg.packageSha256, requireNotNull(media.credentialRevision))
                assertTrue(requireNotNull(media.repository).readOffline(request) {} is CoverUiState.Ready)
            }
        }
    }

    @Test fun quotedIllustrationSurvivesMetadataOnlyReplacementOffline() = runBlocking(Dispatchers.Main) {
        val pkg = install("wenku8")
        body = "quoted-wenku"
        visit(pkg, wenku) {
            download()
            assertEquals(1, requests.count { it == IMAGE })
            body = "only-meta"
            assertEquals(ChapterCacheResult.FAILED, flow.cacheChapter(book, chapter, redownload = true, directory = directory))
            assertEquals(2, requests.count { it == chapter.url })
        }
        visit(reopen(pkg), wenku, offline = true) {
            assertEquals(setOf(chapter.chapterId), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)))
            mount { doc, _, _ -> assertEquals(repaired, doc.content()) }
        }
    }

    @Test fun exactProofIsNotAReplacementAndFailureKeepsOldMedia() = runBlocking(Dispatchers.Main) {
        val pkg = install("wenku8")
        visit(pkg, wenku) {
            download()
            body = "F011"
            download()
            assertEquals(1, requests.count { it == chapter.url })
            assertEquals(ChapterCacheResult.FAILED, flow.cacheChapter(book, chapter, completedMedia = null,
                redownload = true, directory = directory))
            assertEquals(2, requests.count { it == chapter.url })
        }
        visit(reopen(pkg), wenku, offline = true) {
            assertEquals(setOf(chapter.chapterId), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)))
            mount { doc, _, _ -> assertEquals(repaired, doc.content()) }
        }
        visit(pkg, wenku) {
            body = "F012"
            download(replace = true)
            assertEquals(3, requests.count { it == chapter.url })
        }
        visit(reopen(pkg), wenku, offline = true) {
            mount { doc, _, _ -> assertEquals(listOf("文"), doc.content()) }
        }
    }
}
