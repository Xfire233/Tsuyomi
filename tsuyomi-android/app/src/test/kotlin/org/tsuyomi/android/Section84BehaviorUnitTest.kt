/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory

class Section84BehaviorUnitTest {
    @Test
    fun freshnessEvaluates30mFolderAnd15mDetailThresholdsOfflineUnknownAgeSkewAndVerification() {
        val base = 1_700_000_000_000L
        assertEquals(30L * 60_000L, FOLDER_FRESHNESS_MILLIS)
        assertEquals(15L * 60_000L, DETAIL_FRESHNESS_MILLIS)

        assertEquals(
            FreshnessDecision.FRESH_USE_CACHE,
            evaluateFreshness(base, base + FOLDER_FRESHNESS_MILLIS - 1L, FOLDER_FRESHNESS_MILLIS, isOnline = true, manualRefresh = false, requiresVerificationOrUid = false),
        )
        assertEquals(
            FreshnessDecision.STALE_FETCH,
            evaluateFreshness(base, base + FOLDER_FRESHNESS_MILLIS, FOLDER_FRESHNESS_MILLIS, isOnline = true, manualRefresh = false, requiresVerificationOrUid = false),
        )
        assertEquals(
            FreshnessDecision.FRESH_USE_CACHE,
            evaluateFreshness(base, base + DETAIL_FRESHNESS_MILLIS - 1L, DETAIL_FRESHNESS_MILLIS, isOnline = true, manualRefresh = false, requiresVerificationOrUid = false),
        )
        assertEquals(
            FreshnessDecision.STALE_FETCH,
            evaluateFreshness(base, base + DETAIL_FRESHNESS_MILLIS, DETAIL_FRESHNESS_MILLIS, isOnline = true, manualRefresh = false, requiresVerificationOrUid = false),
        )
        // Unknown legacy age, backwards clock skew, partial mirror, and AWAITING_UID/REVERIFICATION_REQUIRED are never fresh.
        assertEquals(
            FreshnessDecision.STALE_FETCH,
            evaluateFreshness(null, base, DETAIL_FRESHNESS_MILLIS, isOnline = true, manualRefresh = false, requiresVerificationOrUid = false),
        )
        assertEquals(
            FreshnessDecision.STALE_FETCH,
            evaluateFreshness(base + 5_000L, base, DETAIL_FRESHNESS_MILLIS, isOnline = true, manualRefresh = false, requiresVerificationOrUid = false),
        )
        assertEquals(
            FreshnessDecision.STALE_FETCH,
            evaluateFreshness(base, base + 1_000L, FOLDER_FRESHNESS_MILLIS, isOnline = true, manualRefresh = false, requiresVerificationOrUid = false, isCompleteSnapshot = false),
        )
        assertEquals(
            FreshnessDecision.STALE_FETCH,
            evaluateFreshness(base, base + 1_000L, FOLDER_FRESHNESS_MILLIS, isOnline = true, manualRefresh = false, requiresVerificationOrUid = true),
        )
        // Manual refresh bypasses age when online; offline never triggers network.
        assertEquals(
            FreshnessDecision.STALE_FETCH,
            evaluateFreshness(base, base + 1_000L, DETAIL_FRESHNESS_MILLIS, isOnline = true, manualRefresh = true, requiresVerificationOrUid = false),
        )
        assertEquals(
            FreshnessDecision.OFFLINE_USE_CACHE,
            evaluateFreshness(null, base, DETAIL_FRESHNESS_MILLIS, isOnline = false, manualRefresh = false, requiresVerificationOrUid = true),
        )
    }

    @Test
    fun requestCoalescerSharesIdenticalOwnerIntentSurvivesSingleObserverCancelAndIsolatesGenerations() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coalescer = SourceRequestCoalescer(scope)
            val keyA1 = SourceRequestKey("src", "ownerA", "gen1", "book:1", SourceRequestIntent.DETAIL)
            val keyA2 = SourceRequestKey("src", "ownerA", "gen2", "book:1", SourceRequestIntent.DETAIL)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<String>()
            val runs = AtomicInteger(0)

            val first = async {
                coalescer.coalesce(keyA1) {
                    runs.incrementAndGet()
                    started.complete(Unit)
                    release.await()
                }
            }
            started.await()
            val second = async {
                coalescer.coalesce(keyA1) {
                    runs.incrementAndGet()
                    "duplicate"
                }
            }
            val otherGen = async {
                coalescer.coalesce(keyA2) {
                    runs.incrementAndGet()
                    "gen2-result"
                }
            }
            assertEquals("gen2-result", otherGen.await())
            // Wait a turn so `second` attaches before cancelling `first`.
            yield()
            first.cancel()
            release.complete("gen1-result")
            assertEquals("gen1-result", second.await())
            assertEquals(2, runs.get())
        } finally {
            scope.cancel()
        }
    }
    @Test
    fun folderPullCoalescesAcrossRoutesUnderSameOwnerRegardlessOfCallerRoute() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coalescer = SourceRequestCoalescer(scope)
            val firstKey = SourceRequestKey("src", "ownerA", "gen1", "favorites", SourceRequestIntent.FOLDER_PULL)
            val secondKey = SourceRequestKey("src", "ownerA", "gen1", "favorites", SourceRequestIntent.FOLDER_PULL)
            assertEquals(firstKey, secondKey)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Boolean>()
            val runs = AtomicInteger(0)

            val first = async {
                coalescer.coalesce(firstKey) {
                    runs.incrementAndGet()
                    started.complete(Unit)
                    release.await()
                }
            }
            started.await()
            val second = async {
                coalescer.coalesce(secondKey) {
                    runs.incrementAndGet()
                    true
                }
            }
            yield()
            release.complete(false)
            assertFalse(first.await())
            assertFalse(second.await())
            assertEquals(1, runs.get())
        } finally {
            scope.cancel()
        }
    }


    @Test
    fun detailAndDirectoryCodecRoundTripIndependentTimestampsAndTreatMissingAsNull() {
        val id = BookIdentity.Remote("org.tsuyomi.wenku8", "123")
        val summary = SourceBookSummary(identity = id, title = "示例书", author = null, coverUrl = null, canonicalUrl = "https://example.com/book/123")
        val detail = SourceBookDetail(summary = summary, description = "简介", tags = emptyList(), status = null)
        val directory = SourceDirectory(bookIdentity = id, chapters = listOf(SourceChapter("c1", "第一章", "https://example.com/book/123/c1")))

        val encodedDetail = SourceValueCodec.encodeDetail(detail, packageRevision = "pkg-1", fetchedAtEpochMillis = 123_456_789L)
        val decodedDetail = SourceValueCodec.decodeTimedDetail(encodedDetail)
        assertEquals(123_456_789L, decodedDetail.fetchedAtEpochMillis)
        assertEquals(detail.summary.title, decodedDetail.value.summary.title)

        val encodedDir = SourceValueCodec.encodeDirectory(directory, fetchedAtEpochMillis = 987_654_321L)
        val decodedDir = SourceValueCodec.decodeTimedDirectory(encodedDir)
        assertEquals(987_654_321L, decodedDir.fetchedAtEpochMillis)
        assertEquals(1, decodedDir.value.chapters.size)

        // Legacy payload without fetchedAtEpochMillis decodes as null (unknown age).
        val legacyDetailJson = String(encodedDetail).replace(Regex(",?\"fetchedAtEpochMillis\":\\d+"), "").encodeToByteArray()
        assertNull(SourceValueCodec.decodeTimedDetail(legacyDetailJson).fetchedAtEpochMillis)
        val legacyDirJson = String(encodedDir).replace(Regex(",?\"fetchedAtEpochMillis\":\\d+"), "").encodeToByteArray()
        assertNull(SourceValueCodec.decodeTimedDirectory(legacyDirJson).fetchedAtEpochMillis)
    }

    @Test
    fun batchUnfavoriteAllowsOwnedSessionEvolutionHaltsOnExternalSwitchAndStopsOnUnresolved() = runBlocking {
        val item1 = batchItem("org.tsuyomi.source.esj", "1", "第一本")
        val item2 = batchItem("org.tsuyomi.source.esj", "2", "第二本")
        val item3 = batchItem("org.tsuyomi.source.esj", "3", "第三本")
        val plan = BatchUnfavoritePlan(
            sourceId = "org.tsuyomi.source.esj",
            sourceName = "ESJZone",
            accountLabel = "uid-a",
            durableOwner = "owner-a",
            ownerGeneration = "gen-a",
            packageSha256 = "pkg-1",
            effectiveGrantFingerprint = "grant-1",
            initialSessionRevision = "rev-1",
            books = listOf(item1, item2, item3),
        )

        // Case 1: book 1 confirmed with owned cookie evolution rev-1 -> rev-2 -> book 2 proceeds.
        var session = BatchSessionSnapshot("owner-a", "gen-a", "pkg-1", "grant-1", true, "rev-1")
        val executed1 = mutableListOf<Pair<String, String>>()
        val res1 = executeBatchUnfavorite(
            plan = plan,
            executeLocalRemoval = { it.map(BatchUnfavoriteItem::title) },
            readSession = { session },
            removeOne = { item, expectedRev ->
                executed1 += item.identity.remoteBookId to expectedRev
                val nextRev = "rev-${executed1.size + 1}"
                session = session.copy(sessionRevision = nextRev)
                BatchRemoteRemoveStep.Confirmed(nextRev)
            },
        )
        assertFalse(res1.ownerSwitched)
        assertEquals(listOf("1" to "rev-1", "2" to "rev-2", "3" to "rev-3"), executed1)
        assertEquals(listOf("第一本", "第二本", "第三本"), res1.report.localProcessed)
        assertEquals(listOf("第一本", "第二本", "第三本"), res1.report.remoteConfirmed)
        assertTrue(res1.report.remoteUnresolved.isEmpty())
        assertTrue(res1.report.notAttempted.isEmpty())

        // Case 2: external account switch between book 1 and book 2 halts book 2 & marks ownerSwitched.
        session = BatchSessionSnapshot("owner-a", "gen-a", "pkg-1", "grant-1", true, "rev-1")
        val executed2 = mutableListOf<String>()
        val res2 = executeBatchUnfavorite(
            plan = plan,
            executeLocalRemoval = { it.map(BatchUnfavoriteItem::title) },
            readSession = { session },
            removeOne = { item, _ ->
                executed2 += item.identity.remoteBookId
                session = session.copy(durableOwner = "owner-b", ownerGeneration = "gen-b", sessionRevision = "rev-b")
                BatchRemoteRemoveStep.Confirmed("rev-2")
            },
        )
        assertTrue(res2.ownerSwitched)
        assertEquals(listOf("1"), executed2)
        assertEquals(listOf("第一本"), res2.report.remoteConfirmed)
        assertEquals(listOf("第二本", "第三本"), res2.report.notAttempted)

        // Case 3: book 1 accepted with interrupted readback -> Unresolved, stops before book 2 without retry.
        session = BatchSessionSnapshot("owner-a", "gen-a", "pkg-1", "grant-1", true, "rev-1")
        val executed3 = mutableListOf<String>()
        val res3 = executeBatchUnfavorite(
            plan = plan,
            executeLocalRemoval = { it.map(BatchUnfavoriteItem::title) },
            readSession = { session },
            removeOne = { item, _ ->
                executed3 += item.identity.remoteBookId
                BatchRemoteRemoveStep.Unresolved()
            },
        )
        assertFalse(res3.ownerSwitched)
        assertEquals(listOf("1"), executed3)
        assertEquals(listOf("第一本", "第二本", "第三本"), res3.report.localProcessed)
        assertTrue(res3.report.remoteConfirmed.isEmpty())
        assertEquals(listOf("第一本"), res3.report.remoteUnresolved)
        assertEquals(listOf("第二本", "第三本"), res3.report.notAttempted)

        // Case 4: unattributed external session change between book 1 and book 2 halts book 2.
        session = BatchSessionSnapshot("owner-a", "gen-a", "pkg-1", "grant-1", true, "rev-1")
        val executed4 = mutableListOf<String>()
        var calls = 0
        val res4 = executeBatchUnfavorite(
            plan = plan,
            executeLocalRemoval = { it.map(BatchUnfavoriteItem::title) },
            readSession = {
                calls++
                if (calls == 3) session.copy(sessionRevision = "rev-external") else session
            },
            removeOne = { item, _ ->
                executed4 += item.identity.remoteBookId
                session = session.copy(sessionRevision = "rev-2")
                BatchRemoteRemoveStep.Confirmed("rev-2")
            },
        )
        assertFalse(res4.ownerSwitched)
        assertEquals(listOf("1"), executed4)
        assertEquals(listOf("第一本"), res4.report.remoteConfirmed)
        assertEquals(listOf("第二本", "第三本"), res4.report.notAttempted)

        // Case 5: local DB failure aborts without calling remote REMOVE.
        var remoteCallsOnLocalFailure = 0
        val res5 = executeBatchUnfavorite(
            plan = plan,
            executeLocalRemoval = { null },
            readSession = { session },
            removeOne = { _, _ ->
                remoteCallsOnLocalFailure++
                BatchRemoteRemoveStep.Confirmed("rev-never")
            },
        )
        assertTrue(res5.localFailed)
        assertEquals(0, remoteCallsOnLocalFailure)
        assertTrue(res5.report.localProcessed.isEmpty())
        assertEquals(listOf("第一本", "第二本", "第三本"), res5.report.notAttempted)

        // Case 6: mid-batch cancellation classifies accepted/in-flight book as Unresolved and emits partial report.
        session = BatchSessionSnapshot("owner-a", "gen-a", "pkg-1", "grant-1", true, "rev-1")
        var cancelledReport: BatchUnfavoriteExecution? = null
        val caught = runCatching {
            executeBatchUnfavorite(
                plan = plan,
                executeLocalRemoval = { it.map(BatchUnfavoriteItem::title) },
                readSession = { session },
                removeOne = { item, _ ->
                    if (item.identity.remoteBookId == "1") {
                        session = session.copy(sessionRevision = "rev-2")
                        BatchRemoteRemoveStep.Confirmed("rev-2")
                    } else {
                        throw kotlinx.coroutines.CancellationException("caller cancelled")
                    }
                },
                classifyCancelled = { it.identity.remoteBookId == "2" },
                onCancelledReport = { cancelledReport = it },
            )
        }.exceptionOrNull()
        assertTrue(caught is kotlinx.coroutines.CancellationException)
        val partial = requireNotNull(cancelledReport)
        assertFalse(partial.ownerSwitched)
        assertEquals(listOf("第一本"), partial.report.remoteConfirmed)
        assertEquals(listOf("第二本"), partial.report.remoteUnresolved)
        assertEquals(listOf("第三本"), partial.report.notAttempted)
    }

    private fun batchItem(sourceId: String, remoteBookId: String, title: String): BatchUnfavoriteItem {
        val id = BookIdentity.Remote(sourceId, remoteBookId)
        return BatchUnfavoriteItem(id, title, SourceBookSummary(identity = id, title = title, author = null, coverUrl = null, canonicalUrl = "https://example.com/book/$remoteBookId"))
    }
}
