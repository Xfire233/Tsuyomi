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
