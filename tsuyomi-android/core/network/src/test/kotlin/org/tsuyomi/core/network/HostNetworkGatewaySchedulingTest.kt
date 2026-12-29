/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.NetworkMethod

class HostNetworkGatewaySchedulingTest {
    @Test fun claimedAdjacentTicketMovesAheadOfBatchWithoutDuplicatingThePhysicalRequest() = runBlocking {
        withTimeout(5_000) {
            val source = grant.copy(sourceId = "fixture.claim")
            val release = CompletableDeferred<Unit>()
            val sent = mutableListOf<String>()
            val gateway = HostNetworkGateway(HostHttpTransport { request ->
                sent += request.url.path
                if (request.url.path == "/active") release.await()
                success(request)
            })
            val active = async(start = CoroutineStart.UNDISPATCHED) { gateway.request(source, read("active")) }
            val batch = async(start = CoroutineStart.UNDISPATCHED) {
                withBackgroundSourceRequests { gateway.request(source, read("batch")) }
            }
            val adjacent = AdjacentSourceRequests()
            val next = async(start = CoroutineStart.UNDISPATCHED) {
                adjacent.run { gateway.request(source, read("next")) }
            }
            adjacent.promote()
            assertEquals(listOf("/active"), sent)
            release.complete(Unit)
            active.await()
            next.await()
            batch.await()
            assertEquals(listOf("/active", "/next", "/batch"), sent)
        }
    }

    @Test fun foregroundPassesBatchWaitersButBatchGetsItsTurnAndCancelledWaiterDoesNotSend() = runBlocking {
        withTimeout(5_000) {
            val source = grant.copy(sourceId = "fixture.priority")
            val release = CompletableDeferred<Unit>()
            val sent = mutableListOf<String>()
            val transport = HostHttpTransport { request ->
                val path = request.url.path
                sent += path
                if (path == "/active") release.await()
                success(request)
            }
            val foreground = HostNetworkGateway(transport)
            val background = HostNetworkGateway(transport)
            val active = async(start = CoroutineStart.UNDISPATCHED) { foreground.request(source, read("active")) }
            val batch = async(start = CoroutineStart.UNDISPATCHED) {
                withBackgroundSourceRequests {
                    background.request(source, read("batch1"))
                    background.request(source, read("batch2"))
                }
            }
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { foreground.request(source, read("cancelled")) }
            val later = (0..5).map { id ->
                async(start = CoroutineStart.UNDISPATCHED) { foreground.request(source, read("foreground$id")) }
            }
            cancelled.cancelAndJoin()
            assertEquals(listOf("/active"), sent)
            release.complete(Unit)
            active.await()
            batch.await()
            later.forEach { it.await() }
            assertEquals(listOf("/active", "/foreground0", "/foreground1", "/foreground2", "/foreground3",
                "/batch1", "/foreground4", "/foreground5", "/batch2"), sent)
        }
    }

    @Test fun claimedChapterPromotesTheQueuedExchangeWithoutRestartingIt() = runBlocking {
        withTimeout(5_000) {
            val release = CompletableDeferred<Unit>()
            val sent = mutableListOf<String>()
            val source = grant.copy(sourceId = "fixture.chapter")
            val gateway = HostNetworkGateway(HostHttpTransport { request ->
                sent += request.url.path
                if (request.url.path == "/active") release.await()
                success(request)
            })
            val active = async(start = CoroutineStart.UNDISPATCHED) { gateway.request(source, read("active")) }
            val batch = async(start = CoroutineStart.UNDISPATCHED) {
                withBackgroundSourceRequests { gateway.request(source, read("batch")) }
            }
            val priority = AdjacentSourceRequests()
            val chapter = async(start = CoroutineStart.UNDISPATCHED) {
                priority.run { gateway.request(source, read("chapter")) }
            }
            val visible = async(start = CoroutineStart.UNDISPATCHED) { gateway.request(source, read("visible")) }
            priority.promote()
            assertEquals(listOf("/active"), sent)
            release.complete(Unit)
            listOf(active, chapter, visible, batch).forEach { it.await() }
            assertEquals(listOf("/active", "/chapter", "/visible", "/batch"), sent)
        }
    }

    @Test fun sentMutationRetainsSourceLaneThroughReadbackWhileLocalAndOtherSourceStillRun() = runBlocking {
        withTimeout(5_000) {
            val origin = grant.origins.single()
            val mutation = ProtectedSourceNativeRule(ProtectedSourceSurface(origin, listOf("mutation")),
                NetworkMethod.POST, null, emptyList(), emptySet(), true)
            val readback = ProtectedSourceNativeRule(ProtectedSourceSurface(origin, listOf("readback")),
                NetworkMethod.GET, null, emptyList(), emptySet(), false)
            val source = grant.copy(sourceId = "fixture.exclusive", protectedNativeRules = listOf(mutation, readback),
                protectedSurfaces = listOf(mutation.initial, readback.initial))
            val sent = mutableListOf<Pair<String, NetworkMethod>>()
            val release = CompletableDeferred<Unit>()
            val transport = HostHttpTransport { request ->
                sent += request.url.path to request.method
                if (request.method == NetworkMethod.POST) release.await()
                success(request)
            }
            val reads = HostNetworkGateway(transport)
            val writer = HostNetworkGateway(transport, nativeSingleHandoff = HostNativeSingleHandoffTransport {
                requireNotNull(it.nativeAcceptance).invoke()
                transport.execute(it)
            })
            reads.request(source, read("local", NetworkCacheMode.DEFAULT))
            val write = async(start = CoroutineStart.UNDISPATCHED) {
                writer.protectedTransaction(source, {}) { tx ->
                    for (rule in listOf(mutation, readback)) {
                        tx.request(rule, "${origin.canonical}/${rule.initial.segments.single()}", emptyMap(),
                            null, null, DecodeMode.UTF8, null, emptyList())
                    }
                }
            }
            val batch = async(start = CoroutineStart.UNDISPATCHED) {
                withBackgroundSourceRequests { reads.request(source, read("batch")) }
            }
            val visible = async(start = CoroutineStart.UNDISPATCHED) { reads.request(source, read("visible")) }
            assertEquals(200, reads.request(source, read("local", NetworkCacheMode.OFFLINE_ONLY)).status)
            assertEquals(200, reads.request(grant.copy(sourceId = "fixture.other"), read("other")).status)
            assertFalse(visible.isCompleted)
            assertFalse(batch.isCompleted)
            assertEquals(listOf("/local", "/mutation", "/other"), sent.map { it.first })
            release.complete(Unit)
            write.await()
            batch.await()
            visible.await()
            assertEquals(listOf("/local", "/mutation", "/other", "/readback", "/visible", "/batch"), sent.map { it.first })
            assertEquals(1, sent.count { it.second == NetworkMethod.POST })
        }
    }

    @Test fun queuedDefaultMissCannotDisplaceALaterQueuedRefresh() = runBlocking {
        withTimeout(5_000) {
            val source = grant.copy(sourceId = "fixture.queued")
            val ordinary = read("queued", NetworkCacheMode.DEFAULT)
            val fresh = ordinary.copy(cache = NetworkCacheMode.NETWORK_ONLY)
            val bodies = listOf("A", "B").iterator()
            val gateway = HostNetworkGateway(HostHttpTransport {
                HostHttpResponse(200, it.url, responseHeaders(), bodies.next().encodeToByteArray())
            }, InMemoryHostNetworkCache())
            val (first, second) = SourceRequestLanes.run(source.sourceId) {
                val miss = async(start = CoroutineStart.UNDISPATCHED) { gateway.request(source, ordinary) }
                val refresh = async(start = CoroutineStart.UNDISPATCHED) {
                    gateway.beginRefresh(source, fresh).use { order ->
                        val response = gateway.request(source, fresh)
                        gateway.rememberLastGood(source, fresh, response, order)
                        response
                    }
                }
                miss to refresh
            }
            assertEquals("A", first.await().text)
            assertEquals("B", second.await().text)
            assertEquals("B", gateway.request(source, ordinary.copy(cache = NetworkCacheMode.OFFLINE_ONLY)).text)
        }
    }

    @Test fun lateRefreshCannotOverwriteANewerDefaultFill() = runBlocking {
        val cache = InMemoryHostNetworkCache()
        val live = read("late", NetworkCacheMode.NETWORK_ONLY)
        val early = HostNetworkGateway(HostHttpTransport { success(it) }, cache)
        val fill = HostNetworkGateway(HostHttpTransport {
            HostHttpResponse(200, it.url, responseHeaders(), "filled".encodeToByteArray())
        }, cache)
        early.beginRefresh(grant, live).use { order ->
            val stale = early.request(grant, live)
            assertEquals("filled", fill.request(grant, live.copy(cache = NetworkCacheMode.DEFAULT)).text)
            early.rememberLastGood(grant, live, stale, order)
        }
        assertEquals("filled", early.request(grant, live.copy(cache = NetworkCacheMode.OFFLINE_ONLY)).text)
    }

    @Test fun staleClassificationsCannotOverwriteOrForgetANewerResponse() = runBlocking {
        withTimeout(5_000) {
            val cache = InMemoryHostNetworkCache()
            val ordinary = read("late", NetworkCacheMode.DEFAULT)
            val old = HostNetworkGateway(HostHttpTransport { success(it) }, cache)
            val refresh = HostNetworkGateway(HostHttpTransport {
                HostHttpResponse(200, it.url, responseHeaders(), "new".encodeToByteArray())
            }, cache)
            val first = old.request(grant, ordinary)
            val hit = old.request(grant, ordinary)
            val release = CompletableDeferred<Unit>()
            val late = async(start = CoroutineStart.UNDISPATCHED) {
                release.await()
                old.rememberLastGood(grant, ordinary, hit, null)
                old.forgetLastGood(grant, ordinary, first)
                old.forgetLastGood(grant, ordinary, hit)
            }
            val fresh = ordinary.copy(cache = NetworkCacheMode.NETWORK_ONLY)
            refresh.beginRefresh(grant, fresh).use { order ->
                refresh.rememberLastGood(grant, fresh, refresh.request(grant, fresh), order)
            }
            release.complete(Unit)
            late.await()
            assertEquals("new", old.request(grant, ordinary.copy(cache = NetworkCacheMode.OFFLINE_ONLY)).text)
        }
    }

    @Test fun rateLimitedResponseIsNotReplayedOrExposedAsRawHeaders() = runBlocking {
        var sent = 0
        val gateway = HostNetworkGateway(HostHttpTransport { request ->
            sent++
            HostHttpResponse(429, request.url, responseHeaders("Retry-After" to "1"), byteArrayOf())
        })
        val response = withBackgroundSourceRequests { gateway.request(grant, read("limited")) }
        assertEquals(429, response.status)
        assertEquals(1, sent)
        assertFalse(response.headers.keys.any { it.equals("Retry-After", ignoreCase = true) })
    }

    private fun read(path: String, cache: NetworkCacheMode = NetworkCacheMode.NETWORK_ONLY) =
        request("${grant.origins.single().canonical}/$path", cache = cache)

    private fun success(request: HostHttpRequest) =
        HostHttpResponse(200, request.url, responseHeaders(), "fixture".encodeToByteArray())
}
