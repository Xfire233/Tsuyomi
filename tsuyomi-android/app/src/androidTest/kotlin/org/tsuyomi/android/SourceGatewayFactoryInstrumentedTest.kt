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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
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
    @Test
    fun authenticatedSearchAuthorityRetiresAtHandoverBeforeNewCredentialsAreAvailable() = runBlocking {
        val pkg = installFixture()
        val binding = SourceGatewayFactory.handoverBinding(pkg)
        val credentials = (context.applicationContext as TsuyomiApplication).sourceCredentials
        val sessions = VerifiedBrowserSessionStore(credentials)
        val original = credentials.handoverActivationSnapshot(binding.sourceId, binding)
        try {
            val pending = requireNotNull(credentials.beginHandover(binding, credentials.handoverState(binding.sourceId).generation))
            val values = binding.origins.associateWith { org.tsuyomi.core.security.VerifiedBrowserSession("session=first", "fixture-agent") }
            assertTrue(sessions.completeHandover(binding, pending, values, requiresStableUid = false))
            val first = SourceGatewayFactory.searchCredentialAuthority(context, pkg)
            assertTrue(first != "anonymous")
            assertEquals(first, SourceGatewayFactory.searchCredentialAuthority(context, pkg))
            requireNotNull(credentials.beginHandover(binding, credentials.handoverState(binding.sourceId).generation))
            val failure = runCatching { SourceGatewayFactory.searchCredentialAuthority(context, pkg) }.exceptionOrNull()
            assertTrue(failure is org.tsuyomi.core.security.CredentialStorageException)
        } finally {
            credentials.restoreHandoverActivationSnapshot(binding.sourceId, original)
        }
    }

    @Test
    fun wenku8_native_http_preserves_cookies_without_spoofing_webview_chrome_user_agent() = runBlocking {
        val pkg = installFixture()
        putCredential(
            sourceId = pkg.manifest.sourceId.value,
            cookieHeader = "jieqiUserInfo=uid123",
            userAgent = "Mozilla/5.0 (Linux; Android 16; V2425A) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36",
        )
        val grant = SourceGatewayFactory.networkGrant(pkg)
        val request = SourceNetworkRequest(
            url = "https://www.wenku8.net/book/1973.htm",
            method = NetworkMethod.GET,
            decode = DecodeMode.UTF8,
            cache = NetworkCacheMode.NETWORK_ONLY,
        )
        var capturedRequest: HostHttpRequest? = null
        val probeWire = object : HostHttpTransport, Closeable {
            override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
                capturedRequest = request
                return HostHttpResponse(200, request.url, HostResponseHeaders.of("content-type" to "text/plain"), "ok".encodeToByteArray())
            }
            override fun close() = Unit
        }
        SourceGatewayFactory.create(context, pkg, probeWire, directActionTokens, persistRawResponses = false).use { gateway ->
            assertEquals("ok", gateway.request(grant, request).text)
        }
        val sent = requireNotNull(capturedRequest)
        assertEquals("jieqiUserInfo=uid123", sent.headers["cookie"])
        assertNull(
            "Wenku8 native HTTP must not inject captured WebView Chrome User-Agent onto OkHttp TLS",
            sent.headers["User-Agent"],
        )
        assertFalse(SourceGatewayFactory.replayCapturedUserAgentOnNativeTransport(pkg))
    }

    @Test
    fun wenku8_verified_get_admits_saved_session_or_explicit_grant_without_wall_clock_expiry_until_challenged() = runBlocking {
        val pkg = installFixture()
        val sourceId = pkg.manifest.sourceId.value
        val origin = pkg.manifest.capabilities.cookies.origins.first()
        val sessions = VerifiedBrowserSessionStore(context)
        val partition = SourceCredentialPartition(sourceId, origin)
        SourceGatewayFactory.resetVerificationFallbackState(sourceId)
        try {
            // Unprompted visible verification route auto-open remains disabled for Wenku8.
            assertFalse(SourceGatewayFactory.automaticVerifiedGetAllowed(pkg))
            // Anonymous cold start (no saved session and no explicit grant) stays disabled.
            assertFalse(SourceGatewayFactory.verifiedGetAllowed(context, pkg))

            // Saved encrypted session enables foreground fallback across restarts until challenged.
            sessions.put(partition, VerifiedBrowserSession("jieqiUserInfo=uid123; cf_clearance=tok1", "Mozilla/5.0 Chrome/120"))
            assertTrue(SourceGatewayFactory.verifiedGetAllowed(context, pkg))

            // Challenge revokes fallback for the current credential revision.
            SourceGatewayFactory.revokeExplicitForegroundVerification(context, pkg)
            assertFalse(SourceGatewayFactory.verifiedGetAllowed(context, pkg))

            // Explicit foreground verification restores fallback with no fixed 30-minute cutoff.
            SourceGatewayFactory.recordExplicitForegroundVerification(context, pkg)
            assertTrue(SourceGatewayFactory.verifiedGetAllowed(context, pkg))
            assertTrue(SourceGatewayFactory.hasExplicitForegroundVerification(context, pkg))

            // Source-wide revocation clears the grant immediately.
            SourceGatewayFactory.revokeExplicitForegroundVerification(sourceId)
            assertFalse(SourceGatewayFactory.verifiedGetAllowed(context, pkg))

            // Fresh revision after a scoped revocation re-enables saved-session fallback.
            SourceGatewayFactory.resetVerificationFallbackState(sourceId)
            SourceGatewayFactory.revokeExplicitForegroundVerification(context, pkg)
            assertFalse(SourceGatewayFactory.verifiedGetAllowed(context, pkg))
            sessions.put(partition, VerifiedBrowserSession("jieqiUserInfo=uid123; cf_clearance=tok2", "Mozilla/5.0 Chrome/120"))
            assertTrue(SourceGatewayFactory.verifiedGetAllowed(context, pkg))
        } finally {
            SourceGatewayFactory.resetVerificationFallbackState(sourceId)
            sessions.delete(partition)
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
