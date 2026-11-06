/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

class HostNetworkGatewayNativeTransactionTest {
    private val origin = HttpsOrigin("https://source.example")
    private val surface = ProtectedSourceSurface(origin, listOf("write", null))
    private val mutation = ProtectedSourceNativeRule(surface, NetworkMethod.POST, null, emptyList(), setOf("authorization"), true)
    private val grant = SourceNetworkGrant("org.tsuyomi.fixture", "1.0.0", setOf(origin), SourceCookieMode.NONE, emptySet(),
        maxConcurrentRequests = 1, requestTimeoutMs = 1000, maxResponseBytes = 1024, protectedSurfaces = listOf(surface), protectedNativeRules = listOf(mutation))
    private fun nativeGateway(transport: HostHttpTransport) = HostNetworkGateway(transport,
        nativeSingleHandoff = HostNativeSingleHandoffTransport { request ->
            requireNotNull(request.nativeAcceptance).invoke(); transport.execute(request)
        })

    @Test fun physicalAcceptancePrecedesOneTransportAndNoSecondMutationIsPossible() = runBlocking {
        var accepted = false; var transports = 0
        val gateway = nativeGateway(HostHttpTransport { request ->
            assertTrue(accepted); transports++
            assertEquals("Bearer secret", request.headers["Authorization"])
            HostHttpResponse(200, request.url, HostResponseHeaders.empty(), byteArrayOf())
        })
        gateway.protectedTransaction(grant, {}) { session ->
            session.request(mutation, "https://source.example/write/book", mapOf("Authorization" to "Bearer secret"),
                "book=book".encodeToByteArray(), "application/x-www-form-urlencoded; charset=UTF-8", DecodeMode.UTF8, null, emptyList()) { accepted = true }
            rejected { session.request(mutation, "https://source.example/write/book", mapOf("Authorization" to "Bearer secret"), null, null, DecodeMode.UTF8, null, emptyList()) }
        }
        assertEquals(1, transports)
    }
    @Test fun deniedAcceptanceNeverHandsOffAndRetainedLaneHandleExpires() = runBlocking {
        var transports = 0; lateinit var retained: ProtectedSourceTransaction
        val gateway = nativeGateway(HostHttpTransport { request -> transports++; HostHttpResponse(200, request.url, HostResponseHeaders.empty(), byteArrayOf()) })
        gateway.protectedTransaction(grant, {}) { session ->
            retained = session
            rejected { session.request(mutation, "https://source.example/write/book", mapOf("authorization" to "secret"), null, null,
                DecodeMode.UTF8, null, emptyList()) { throw HostNetworkException(HostNetworkError.CANCELLED) } }
        }
        try { retained.request(mutation, "https://source.example/write/book", mapOf("authorization" to "secret"), null, null, DecodeMode.UTF8, null, emptyList()); fail("Expired lane executed") }
        catch (_: IllegalStateException) { }
        assertEquals(0, transports)
    }
    @Test fun ungrantedContextIdentityPathAliasesAndOrdinaryProtectedMethodsStayDenied() = runBlocking {
        var transports = 0
        val gateway = nativeGateway(HostHttpTransport { request -> transports++; HostHttpResponse(200, request.url, HostResponseHeaders.empty(), byteArrayOf()) })
        val forged = ProtectedSourceNativeRule(surface, NetworkMethod.POST, null, emptyList(), setOf("authorization"), true)
        gateway.protectedTransaction(grant, {}) { session ->
            rejected { session.request(forged, "https://source.example/write/book", mapOf("authorization" to "secret"), null, null, DecodeMode.UTF8, null, emptyList()) }
            for (alias in listOf("book%2Fother", "%252e", "..", "book#fragment")) {
                rejected { session.request(mutation, "https://source.example/write/$alias", mapOf("authorization" to "secret"), null, null, DecodeMode.UTF8, null, emptyList()) }
            }
        }
        for (method in NetworkMethod.entries) {
            rejected { gateway.request(grant, SourceNetworkRequest("https://source.example/write/book?mode=other", method, cache = NetworkCacheMode.NETWORK_ONLY)) }
        }
        assertEquals(0, transports)
    }
    @Test fun signedGetMutationAdmitsOneExactBuilderRequestButNotOtherOriginMethodOrReferrer() = runBlocking {
        val declaration = ProtectedSourceMutationRule(origin, NetworkMethod.GET)
        val scoped = grant.copy(protectedNativeRules = emptyList(), protectedMutationRules = listOf(declaration))
        val exact = ProtectedSourceNativeRule(ProtectedSourceSurface(origin, listOf("favorites", "add")),
            NetworkMethod.GET, null, emptyList(), emptySet(), true)
        var calls = 0
        val gateway = nativeGateway(HostHttpTransport { request ->
            calls++
            HostHttpResponse(200, request.url, HostResponseHeaders.empty(), byteArrayOf())
        })
        gateway.protectedTransaction(scoped, {}) { session ->
            val otherOrigin = HttpsOrigin("https://other.example")
            val invalid = listOf(
                ProtectedSourceNativeRule(exact.initial, NetworkMethod.POST, null, emptyList(), emptySet(), true),
                ProtectedSourceNativeRule(ProtectedSourceSurface(otherOrigin, listOf("add")), NetworkMethod.GET, null, emptyList(), emptySet(), true),
                ProtectedSourceNativeRule(exact.initial, NetworkMethod.GET, ProtectedSourceSurface(otherOrigin, emptyList()), emptyList(), emptySet(), true),
                ProtectedSourceNativeRule(exact.initial, NetworkMethod.GET, null, emptyList(), emptySet(), false),
            )
            for (rule in invalid) rejected {
                session.request(rule, "https://source.example/favorites/add", emptyMap(), null, null, DecodeMode.UTF8, null, emptyList())
            }
            assertEquals(0, calls)
            session.request(exact, "https://source.example/favorites/add?book=7", emptyMap(), null, null, DecodeMode.UTF8, null, emptyList())
            rejected { session.request(exact, "https://source.example/favorites/add?book=7", emptyMap(), null, null, DecodeMode.UTF8, null, emptyList()) }
        }
        assertEquals(1, calls)
    }

    @Test fun nativeHeadersRejectDuplicatesControlsAndExtraInsertions() = runBlocking {
        var transports = 0
        val gateway = nativeGateway(HostHttpTransport { request -> transports++; HostHttpResponse(200, request.url, HostResponseHeaders.empty(), byteArrayOf()) })
        gateway.protectedTransaction(grant, {}) { session ->
            for (headers in listOf(mapOf("Authorization" to "secret", "authorization" to "secret"), mapOf("Authorization" to "secret\r\nx: y"), mapOf("Authorization" to "secret", "X-Extra" to "extra"))) {
                rejected { session.request(mutation, "https://source.example/write/book", headers, null, null, DecodeMode.UTF8, null, emptyList()) }
            }
        }
        assertEquals(0, transports)
    }
    @Test fun preflightRedirectRequiresEveryExactDeclaredGetAndMutationNeverFollowsRedirect() = runBlocking {
        val token = ProtectedSourceSurface(origin, listOf("preflight"))
        val final = ProtectedSourceSurface(origin, listOf("token-result"))
        val read = ProtectedSourceNativeRule(token, NetworkMethod.POST, null, listOf(final), emptySet(), false)
        val expanded = grant.copy(protectedNativeRules = grant.protectedNativeRules + read, protectedSurfaces = grant.protectedSurfaces + listOf(token, final))
        var calls = 0
        val gateway = nativeGateway(HostHttpTransport { request ->
            calls++
            if (request.url.path == "/preflight") HostHttpResponse(303, request.url, HostResponseHeaders.of("location" to "/token-result?id=book"), byteArrayOf())
            else HostHttpResponse(200, request.url, HostResponseHeaders.empty(), byteArrayOf())
        })
        gateway.protectedTransaction(expanded, {}) { session ->
            session.request(read, "https://source.example/preflight", emptyMap(), "book=book".encodeToByteArray(), "application/x-www-form-urlencoded; charset=UTF-8", DecodeMode.UTF8, null,
                listOf("https://source.example/token-result?id=book"))
        }
        assertEquals(2, calls)
        gateway.protectedTransaction(expanded, {}) { session ->
            rejected { session.request(read, "https://source.example/preflight", emptyMap(), null, null, DecodeMode.UTF8, null, listOf("https://source.example/token-result?id=other")) }
        }
        assertEquals(3, calls)
    }
    @Test fun ordinaryTransportNeverSuppliesAnImplicitNativeFallback() = runBlocking {
        var calls = 0
        val gateway = HostNetworkGateway(HostHttpTransport { request -> calls++; HostHttpResponse(200, request.url, HostResponseHeaders.empty(), byteArrayOf()) })
        assertFalse(gateway.hasNativeSingleHandoffTransport)
        try { gateway.protectedTransaction(grant, {}) { fail("Ordinary transport entered native lane") }; fail("Native provider omission admitted") }
        catch (_: HostNativeTransportUnavailableException) { }
        assertEquals(0, calls)
    }
    @Test fun unacceptedFakeResponseCannotBecomeNativeSuccess() = runBlocking {
        val gateway = HostNetworkGateway(HostHttpTransport { throw AssertionError("Ordinary fallback") },
            nativeSingleHandoff = HostNativeSingleHandoffTransport { request -> HostHttpResponse(200, request.url, HostResponseHeaders.empty(), byteArrayOf()) })
        var accepted = false
        gateway.protectedTransaction(grant, {}) { session ->
            rejected { session.request(mutation, "https://source.example/write/book", mapOf("Authorization" to "secret"), null, null, DecodeMode.UTF8, null, emptyList()) { accepted = true } }
        }
        assertFalse(accepted)
    }
    @Test fun ambiguousMediaUnsupportedAutoDecoderAndResponseCapAreNativeFailures() = runBlocking {
        val read = ProtectedSourceNativeRule(surface, NetworkMethod.GET, null, emptyList(), emptySet(), false, 8)
        val readGrant = grant.copy(protectedNativeRules = listOf(read))
        val responses = listOf(
            HostResponseHeaders.of("content-type" to "application/json", "Content-Type" to "text/html"),
            HostResponseHeaders.of("content-type" to "application/json; charset=unsupported"),
        )
        responses.forEach { headers ->
            val gateway = nativeGateway(HostHttpTransport { request -> HostHttpResponse(200, request.url, headers, "{}".encodeToByteArray()) })
            gateway.protectedTransaction(readGrant, {}) { session ->
                rejected { session.request(read, "https://source.example/write/book", emptyMap(), null, null, DecodeMode.AUTO, null, emptyList()) }
            }
        }
        val capped = nativeGateway(HostHttpTransport { request ->
            assertEquals(8, request.maxResponseBytes)
            HostHttpResponse(200, request.url, HostResponseHeaders.empty(), ByteArray(9))
        })
        capped.protectedTransaction(readGrant, {}) { session ->
            rejected { session.request(read, "https://source.example/write/book", emptyMap(), null, null, DecodeMode.UTF8, null, emptyList()) }
        }
    }

    @Test fun preacceptNativeRefusalsPreserveTypedFailureAndDiagnosticWithoutAcceptanceOrReplay() = runBlocking {
        for (error in listOf(HostNetworkError.DISALLOWED_ORIGIN, HostNetworkError.TIMEOUT)) {
            val original = HostNetworkException(error, "native-preaccept-${error.name.lowercase()}")
            var nativeCalls = 0; var accepted = 0
            val gateway = HostNetworkGateway(HostHttpTransport { throw AssertionError("Ordinary native fallback") },
                nativeSingleHandoff = HostNativeSingleHandoffTransport { nativeCalls++; throw original })
            gateway.protectedTransaction(grant, {}) { session ->
                try {
                    session.request(mutation, "https://source.example/write/book", mapOf("Authorization" to "secret"),
                        null, null, DecodeMode.UTF8, null, emptyList()) { accepted++ }
                    fail("Pre-acceptance native refusal returned success")
                } catch (failure: HostNetworkException) {
                    assertSame(original, failure)
                    assertEquals(error, failure.error); assertEquals(original.diagnosticId, failure.diagnosticId)
                }
                try {
                    session.request(mutation, "https://source.example/write/book", mapOf("Authorization" to "secret"),
                        null, null, DecodeMode.UTF8, null, emptyList()) { accepted++ }
                    fail("Refused mutation replayed")
                } catch (failure: HostNetworkException) { assertEquals(HostNetworkError.CANCELLED, failure.error) }
            }
            assertEquals(1, nativeCalls); assertEquals(0, accepted)
        }
    }

    @Test fun nativeReadCookieMetadataRefreshPreservesCustodyButChangedCredentialsRequireFreshCapture() = runBlocking {
        val account = ProtectedSourceSurface(origin, listOf("account"))
        val rule = ProtectedSourceReadRule("account.read", account, emptyList(), null)
        val cookieGrant = grant.copy(cookieMode = SourceCookieMode.SOURCE_SCOPED, cookieOrigins = setOf(origin),
            protectedReadRules = listOf(rule), protectedSurfaces = grant.protectedSurfaces + account)
        val read = SourceNetworkRequest("https://source.example/account", NetworkMethod.GET,
            decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
        val context = ProtectedSourceRequestContext(rule, read, emptyList())
        val observedCookies = mutableListOf<String?>()
        val gateway = HostNetworkGateway(HostHttpTransport { throw AssertionError("Ordinary native fallback") },
            nativeSingleHandoff = HostNativeSingleHandoffTransport { request ->
                requireNotNull(request.nativeAcceptance).invoke()
                observedCookies += request.headers["cookie"]
                val headers = when (observedCookies.size) {
                    1 -> HostResponseHeaders.of("Set-Cookie" to "session=original; Path=/; Max-Age=3600; Secure")
                    2 -> HostResponseHeaders.of("Set-Cookie" to "session=replacement; Path=/; Max-Age=7200; Secure")
                    3 -> HostResponseHeaders.empty()
                    else -> throw AssertionError("Unexpected native retry")
                }
                HostHttpResponse(200, request.url, headers, "account".encodeToByteArray())
            }, nativeCookieAuthorityKey = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 1 }, "HmacSHA256"))
        gateway.importSourceCookies(cookieGrant, origin, "session=original; preference=light", listOf(
            "session=original; Domain=source.example; Path=/; Secure",
            "preference=light; Domain=source.example; Path=/; Secure",
        ))
        val original = gateway.captureCookieCustody(cookieGrant, rule.operation, read.url)

        assertEquals(200, gateway.request(cookieGrant, read, protectedContext = context, cookieCustody = original).status)
        original.admit()
        assertEquals(listOf("session=original; preference=light"), observedCookies)

        val cancellation = runCatching {
            gateway.request(cookieGrant, read, protectedContext = context, cookieCustody = original)
        }.exceptionOrNull()
        assertTrue(cancellation is java.util.concurrent.CancellationException)
        assertEquals(2, observedCookies.size)
        assertTrue(runCatching { original.admit() }.exceptionOrNull() is java.util.concurrent.CancellationException)

        val fresh = gateway.captureCookieCustody(cookieGrant, rule.operation, read.url)
        assertNotEquals(original.authority, fresh.authority)
        assertEquals(200, gateway.request(cookieGrant, read, protectedContext = context, cookieCustody = fresh).status)
        fresh.admit()
        assertEquals(listOf("session=original; preference=light", "session=original; preference=light",
            "session=replacement; preference=light"), observedCookies)
        assertTrue(runCatching { original.admit() }.exceptionOrNull() is java.util.concurrent.CancellationException)
    }

    @Test fun capturedHomeWithoutCookieCustodyCannotFallBackOrPublishBeforeAcceptance() = runBlocking {
        val home = ProtectedSourceSurface(origin, listOf("list-21", "1.html"))
        val homeRule = ProtectedSourceReadRule("home.read", home, emptyList(), null)
        val homeGrant = grant.copy(protectedReadRules = listOf(homeRule), protectedSurfaces = listOf(home))
        val read = SourceNetworkRequest("https://source.example/list-21/1.html", NetworkMethod.GET,
            decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
        val context = ProtectedSourceRequestContext(homeRule, read, emptyList())
        val ordinary = HostHttpTransport { throw AssertionError("Captured Home used ordinary fallback") }
        try {
            HostNetworkGateway(ordinary).request(homeGrant, read, protectedContext = context)
            fail("Home without native transport published")
        } catch (_: HostNativeTransportUnavailableException) { }
        val unaccepted = HostNetworkGateway(ordinary, nativeSingleHandoff = HostNativeSingleHandoffTransport { request ->
            HostHttpResponse(200, request.url, HostResponseHeaders.empty(), "unaccepted home".encodeToByteArray())
        })
        try {
            unaccepted.request(homeGrant, read, protectedContext = context)
            fail("Home without physical acceptance published")
        } catch (failure: HostNetworkException) { assertEquals(HostNetworkError.INVALID_REQUEST, failure.error) }
        var physicalBoundary = false
        val denial = HostNetworkException(HostNetworkError.CANCELLED, "home-acceptance-denied")
        val rejected = HostNetworkGateway(ordinary, nativeSingleHandoff = HostNativeSingleHandoffTransport { request ->
            physicalBoundary = true
            requireNotNull(request.nativeAcceptance).invoke()
            throw AssertionError("Rejected Home reached HTTP publication")
        })
        try {
            rejected.request(homeGrant, read, protectedContext = context, admission = {
                if (physicalBoundary) throw denial
            })
            fail("Home with rejected physical admission published")
        } catch (failure: HostNetworkException) { assertSame(denial, failure) }
    }

    private suspend fun rejected(block: suspend () -> Unit) {
        try { block(); fail("Unreviewed native request admitted") } catch (_: HostNetworkException) { }
    }
}
