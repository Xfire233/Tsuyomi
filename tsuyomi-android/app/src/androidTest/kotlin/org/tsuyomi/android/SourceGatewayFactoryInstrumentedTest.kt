/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.NetworkCacheState
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceNetworkRequest

@RunWith(AndroidJUnit4::class)
internal class SourceGatewayFactoryInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @Test
    fun successive_factory_sessions_reuse_the_raw_store_but_own_their_transports() = runBlocking {
        val pkg = installFixture()
        val grant = SourceGatewayFactory.networkGrant(pkg)
        val request = SourceNetworkRequest(
            url = "https://www.wenku8.net/book/1.htm",
            method = NetworkMethod.GET,
            decode = DecodeMode.UTF8,
        )
        val isolatedRoot = Files.createTempDirectory(context.cacheDir.toPath(), "gateway-cache-").toFile()
        val cacheContext = object : ContextWrapper(context) {
            override fun getCacheDir(): File = isolatedRoot
        }
        try {
            val firstWire = ClosingWire("first session")
            SourceGatewayFactory.create(cacheContext, pkg, firstWire, directActionTokens).use { gateway ->
                assertEquals(NetworkCacheState.MISS, gateway.request(grant, request).cacheState)
            }
            assertTrue(firstWire.closed)

            val namespace = isolatedRoot.resolve("source-network-cache")
            val entry = requireNotNull(namespace.resolve("responses").listFiles()).single()
            // A fresh quota-store init would adopt the newest on-disk timestamp as its LRU clock.
            // Seed the probe AFTER the first store is initialized; compare timestamps, not timings.
            val probe = namespace.resolve("clock-probe").apply {
                writeText("not a raw entry")
                assertTrue(setLastModified(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)))
            }
            val probeTime = probe.lastModified()
            assertTrue(probeTime > entry.lastModified())

            val nativeWire = ClosingWire("second native")
            val verifiedWire = ClosingWire("verified GET")
            val (native, verified) = SourceGatewayFactory.createSessionGateways(
                cacheContext, pkg, nativeWire, verifiedWire, directActionTokens,
            )
            requireNotNull(verified).use { sibling ->
                native.use { gateway ->
                    assertEquals("first session", gateway.request(grant, request.copy(cache = NetworkCacheMode.OFFLINE_ONLY)).text)
                    assertTrue("Constructing another native gateway must not repeat the init scan", entry.lastModified() < probeTime)
                    assertEquals("second native", gateway.request(grant, request.copy(cache = NetworkCacheMode.NETWORK_ONLY)).text)
                }
                assertTrue(nativeWire.closed)
                assertEquals("first session", sibling.request(grant, request).text)
                assertTrue("Constructing a verified GET gateway must not repeat the init scan", entry.lastModified() < probeTime)
                assertEquals("verified GET", sibling.request(grant, request.copy(cache = NetworkCacheMode.NETWORK_ONLY)).text)
            }
            assertTrue(verifiedWire.closed)
        } finally {
            isolatedRoot.deleteRecursively()
        }
    }

    private class ClosingWire(private val body: String) : HostHttpTransport, Closeable {
        var closed = false
            private set

        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            check(!closed)
            return HostHttpResponse(200, request.url, HostResponseHeaders.of("content-type" to "text/plain"), body.encodeToByteArray())
        }

        override fun close() { closed = true }
    }
}
