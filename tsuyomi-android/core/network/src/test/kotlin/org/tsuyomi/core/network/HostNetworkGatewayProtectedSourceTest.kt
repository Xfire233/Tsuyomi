/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

class HostNetworkGatewayProtectedSourceTest {
    @Test fun publicMediaIsAnonymousAcrossUnlistedCdnRedirectsAndCannotStoreSourceCookies() = runBlocking {
        val publicCalls = mutableListOf<HostHttpRequest>()
        val privateCalls = mutableListOf<HostHttpRequest>()
        val gateway = HostNetworkGateway(HostHttpTransport { value ->
            privateCalls += value
            HostHttpResponse(200, value.url, responseHeaders("content-type" to "image/png"), byteArrayOf(1))
        }, publicResourceTransport = HostPublicResourceTransport { value ->
            publicCalls += value
            if (publicCalls.size == 1) HostHttpResponse(302, value.url,
                responseHeaders("location" to "https://unlisted-cdn.example/image.png", "set-cookie" to "sid=poison; Secure; Path=/"), byteArrayOf())
            else HostHttpResponse(200, value.url, responseHeaders("content-type" to "image/png"), byteArrayOf(2))
        })
        gateway.importSourceCookies(grant, origin, "sid=original", null)
        val response = gateway.fetchPublicMedia(grant, "${origin.canonical}/image.png") {}
        assertArrayEquals(byteArrayOf(2), response.bytes)
        assertEquals(listOf("www.wenku8.net", "unlisted-cdn.example"), publicCalls.map { it.url.host })
        assertTrue(publicCalls.all { it.method == NetworkMethod.GET && it.referrer == null && it.body == null && it.headers.keys == setOf("Accept") })
        assertTrue(privateCalls.isEmpty())
        gateway.fetchMedia(grant, "${origin.canonical}/private-image.png", null)
        assertEquals("sid=original", privateCalls.single().headers["cookie"])
    }

    @Test fun publicMediaFailureNeverEscalatesIntoPrivateTransport() = runBlocking<Unit> {
        var calls = 0
        val gateway = HostNetworkGateway(HostHttpTransport { throw AssertionError("Authenticated fallback") },
            publicResourceTransport = HostPublicResourceTransport { value ->
                calls++
                HostHttpResponse(401, value.url, responseHeaders("set-cookie" to "sid=challenge"), byteArrayOf())
            })
        assertEquals(HostNetworkError.TRANSPORT, assertHostFailure {
            gateway.fetchPublicMedia(grant, "https://new-cdn.example/private.png") {}
        }.error)
        assertEquals(1, calls)
        val unavailable = HostNetworkGateway(HostHttpTransport { throw AssertionError("Ordinary fallback") })
        assertHostFailure { unavailable.fetchPublicMedia(grant, "${origin.canonical}/image.png") {} }
    }

    @Test fun authenticatedMediaCannotRedirectIntoAnotherCredentialOrigin() = runBlocking {
        val other = HttpsOrigin("https://other.example")
        val scoped = grant.copy(origins = grant.origins + other, cookieOrigins = grant.cookieOrigins + other)
        val calls = mutableListOf<HostHttpRequest>()
        val gateway = HostNetworkGateway(HostHttpTransport { value ->
            calls += value
            HostHttpResponse(302, value.url, responseHeaders("location" to "https://other.example/image.png"), byteArrayOf())
        })
        gateway.importSourceCookies(scoped, origin, "sid=first", null)
        gateway.importSourceCookies(scoped, other, "sid=second", null)
        assertEquals(HostNetworkError.REDIRECT_DISALLOWED, assertHostFailure {
            gateway.fetchMedia(scoped, "${origin.canonical}/image.png", "https://other.example/book")
        }.error)
        assertEquals(1, calls.size)
        assertEquals("sid=first", calls.single().headers["cookie"])
        assertNull(calls.single().referrer)
    }

    @Test fun unrelatedSearchGetAndPostMayReuseOnlyExactDeclaredSameOriginRootHeader() = runBlocking {
        val root = "https://www.wenku8.net/"
        val rootSurface = ProtectedSourceSurface(origin, emptyList())
        val rootGrant = protectedGrant.copy(protectedSurfaces = protectedGrant.protectedSurfaces + rootSurface, protectedReadRootReferrers = setOf(root))
        val transport = RecordingTransport(); val gateway = HostNetworkGateway(transport)
        for (method in listOf(NetworkMethod.GET, NetworkMethod.POST)) {
            gateway.request(rootGrant, request("https://www.wenku8.net/search.php").copy(method = method,
                form = if (method == NetworkMethod.POST) mapOf("term" to "novel") else null, referrerUrl = root))
        }
        assertEquals(2, transport.requests.size)
        for (alias in listOf("https://www.wenku8.net", "$root?token=x", "https://WWW.wenku8.net/", "$root%2e")) {
            assertHostFailure { gateway.request(rootGrant, request("https://www.wenku8.net/search.php").copy(referrerUrl = alias)) }
        }
        assertHostFailure { gateway.request(rootGrant, request(root)) }
        assertHostFailure { gateway.request(rootGrant, request("$root?different=1")) }
        val other = HttpsOrigin("https://other.example")
        assertHostFailure { gateway.request(rootGrant.copy(origins = rootGrant.origins + other), request("https://other.example/search.php").copy(referrerUrl = root)) }
        assertHostFailure { gateway.request(rootGrant.copy(protectedReadRootReferrers = emptySet()), request("https://www.wenku8.net/search.php").copy(referrerUrl = root)) }
        assertEquals(2, transport.requests.size)
    }

    @Test fun prePolicyCachedRedirectResponsesCannotBypassNewProtectedGrant() = runBlocking {
        val transport = RecordingTransport(); val gateway = HostNetworkGateway(transport)
        val ordinary = request().copy(cache = NetworkCacheMode.DEFAULT)
        val cached = SourceNetworkResponse(200, "https://www.wenku8.net/private/42/favorite", emptyMap(), "synthetic", null, DecodeMode.UTF8, NetworkCacheState.MISS, "fixture-id")
        gateway.rememberLastGood(grant.copy(remoteAddPolicy = null), ordinary, cached)
        assertHostFailure { gateway.request(protectedGrant, ordinary) }
        assertHostFailure { gateway.request(protectedGrant, ordinary.copy(cache = NetworkCacheMode.OFFLINE_ONLY)) }
        assertTrue(transport.requests.isEmpty())
    }

    private val origin = HttpsOrigin("https://www.wenku8.net")
    private val surface = ProtectedSourceSurface(origin, listOf("private", null, "favorite"))
    private val redirect = ProtectedSourceSurface(origin, listOf("private", "result"))
    private val referrer = ProtectedSourceSurface(origin, listOf("private", "account"))
    private val rule = ProtectedSourceReadRule("favorites.read", surface, listOf(redirect), referrer)
    private val protectedGrant = grant.copy(remoteAddPolicy = null, protectedReadRules = listOf(rule), protectedSurfaces = listOf(surface, redirect, referrer))
    private val exact = request("https://www.wenku8.net/private/42/favorite?mode=read&page=1").copy(referrerUrl = "https://www.wenku8.net/private/account")
    private fun context() = ProtectedSourceRequestContext(rule, exact, listOf("https://www.wenku8.net/private/result?page=1"))
    private fun nativeGateway(transport: HostHttpTransport) = HostNetworkGateway(
        HostHttpTransport { throw AssertionError("Protected read used ordinary transport") },
        nativeSingleHandoff = HostNativeSingleHandoffTransport { request ->
            requireNotNull(request.nativeAcceptance).invoke()
            transport.execute(request)
        },
    )

    @Test fun ordinaryMethodsQueriesAndEncodedAliasesNeverReachTransport() = runBlocking {
        val transport = RecordingTransport(); val gateway = HostNetworkGateway(transport)
        for (method in NetworkMethod.entries) for (path in listOf("/private/42/favorite", "/%70rivate/42/favorite", "/private/%34%32/favorite", "/private/other/favorite")) {
            val error = assertHostFailure { gateway.request(protectedGrant, request("${origin.canonical}$path?changed=yes").copy(method = method)) }
            assertEquals(HostNetworkError.INVALID_REQUEST, error.error)
        }
        assertTrue(transport.requests.isEmpty())
    }
    @Test fun ambiguousPathsReferrersCacheAndMediaFailClosed() = runBlocking {
        val transport = RecordingTransport(); val gateway = HostNetworkGateway(transport)
        for (path in listOf("/private/a%2Fb/favorite", "/private/%252E/favorite", "/private/../favorite", "/private/%2e/favorite", "/private/42/favorite#x")) {
            assertHostFailure { gateway.request(protectedGrant, request(origin.canonical + path)) }
        }
        assertHostFailure { gateway.request(protectedGrant, request().copy(referrerUrl = exact.referrerUrl)) }
        for (cache in NetworkCacheMode.entries) assertHostFailure { gateway.request(protectedGrant, exact.copy(cache = cache)) }
        assertHostFailure { gateway.fetchMedia(protectedGrant, exact.url, null) }
        assertHostFailure { gateway.fetchMedia(protectedGrant, "${origin.canonical}/image.png", exact.referrerUrl) }
        val response = SourceNetworkResponse(200, exact.url, emptyMap(), "fixture", null, DecodeMode.UTF8, NetworkCacheState.MISS, "fixture-id")
        assertHostFailure { gateway.rememberLastGood(protectedGrant, exact, response) }
        assertTrue(transport.requests.isEmpty())
    }
    @Test fun ordinaryRedirectCannotReachReservedPath() = runBlocking {
        val calls = mutableListOf<HostHttpRequest>()
        val gateway = HostNetworkGateway(HostHttpTransport { value -> calls += value; HostHttpResponse(302, value.url, responseHeaders("location" to exact.url), byteArrayOf()) })
        assertHostFailure { gateway.request(protectedGrant, request()) }
        assertEquals(1, calls.size)
    }
    @Test fun exactNativeReadFollowsOnlyOrderedDeclaredRedirects() = runBlocking {
        val calls = mutableListOf<HostHttpRequest>()
        val gateway = nativeGateway(HostHttpTransport { value ->
            calls += value
            if (calls.size == 1) HostHttpResponse(302, value.url, responseHeaders("location" to context().redirects.single()), byteArrayOf())
            else HostHttpResponse(200, value.url, responseHeaders("content-type" to "text/html; charset=utf-8"), "ok".encodeToByteArray())
        })
        val result = gateway.request(protectedGrant, exact, protectedContext = context())
        assertEquals(NetworkCacheState.BYPASSED, result.cacheState); assertEquals(2, calls.size)
    }
    @Test fun nativeContextCannotChangeQueryMethodHeadersOrGrantIdentity() = runBlocking {
        val transport = RecordingTransport(); val gateway = HostNetworkGateway(transport)
        for (actual in listOf(exact.copy(url = exact.url + "&x=1"), exact.copy(method = NetworkMethod.HEAD), exact.copy(headers = mapOf("Accept" to "text/html")), exact.copy(decode = DecodeMode.AUTO))) {
            assertHostFailure { gateway.request(protectedGrant, actual, protectedContext = context()) }
        }
        val forgedRule = ProtectedSourceReadRule(rule.operation, surface, listOf(redirect), referrer)
        assertHostFailure { gateway.request(protectedGrant, exact, protectedContext = ProtectedSourceRequestContext(forgedRule, exact, context().redirects)) }
        assertTrue(transport.requests.isEmpty())
    }
    @Test fun mismatchedOrRepeatedNativeRedirectStopsBeforeNextHop() = runBlocking {
        val calls = mutableListOf<HostHttpRequest>()
        val gateway = nativeGateway(HostHttpTransport { value -> calls += value; HostHttpResponse(302, value.url, responseHeaders("location" to "${origin.canonical}/private/result?page=2"), byteArrayOf()) })
        assertEquals(HostNetworkError.REDIRECT_DISALLOWED, assertHostFailure { gateway.request(protectedGrant, exact, protectedContext = context()) }.error)
        assertEquals(1, calls.size)
    }
    @Test fun legacyContextCannotEscapeModernProtectionButUnrelatedSearchPostStillWorks() = runBlocking {
        val transport = RecordingTransport(); val gateway = HostNetworkGateway(transport)
        val legacy = RemoteOperationRequestPolicy(origin, NetworkMethod.GET, "/private/42/favorite", emptyMap())
        assertHostFailure { gateway.request(protectedGrant.copy(remoteReadPolicy = legacy), request("${origin.canonical}/private/42/favorite"), remoteLibraryReadContext(legacy, null)) }
        gateway.request(protectedGrant, request("${origin.canonical}/search").copy(method = NetworkMethod.POST, form = mapOf("term" to "novel")))
        assertEquals(1, transport.requests.size)
    }
    @Test fun leaseAdmissionIsRecheckedBeforeEachPhysicalHop() = runBlocking {
        var retired = false; val calls = mutableListOf<HostHttpRequest>()
        val gateway = nativeGateway(HostHttpTransport { value -> calls += value; retired = true; HostHttpResponse(302, value.url, responseHeaders("location" to context().redirects.single()), byteArrayOf()) })
        try {
            gateway.request(protectedGrant, exact, protectedContext = context(), admission = { if (retired) throw java.util.concurrent.CancellationException() })
            fail("Expected lease cancellation")
        } catch (_: java.util.concurrent.CancellationException) { }
        assertEquals(1, calls.size)
    }
    @Test fun observeOnlyRuleReturnsSingleSameOriginLocationWithoutFollowing() = runBlocking {
        val findpost = ProtectedSourceSurface(origin, listOf("forum.php"))
        val observe = ProtectedSourceReadRule("forum.resolve", findpost, emptyList(), null, observeRedirect = true)
        val observeGrant = grant.copy(remoteAddPolicy = null, protectedReadRules = listOf(observe), protectedSurfaces = listOf(findpost))
        val read = request("${origin.canonical}/forum.php?mod=redirect&goto=findpost&ptid=1&pid=9")
        val context = ProtectedSourceRequestContext(observe, read, emptyList())
        fun gateway(calls: MutableList<HostHttpRequest>, vararg location: String) = nativeGateway(HostHttpTransport { value ->
            calls += value; HostHttpResponse(301, value.url, responseHeaders(*location.map { "location" to it }.toTypedArray()), byteArrayOf())
        })
        val calls = mutableListOf<HostHttpRequest>()
        val result = gateway(calls, "forum.php?mod=viewthread&tid=1&page=3#pid9").request(observeGrant, read, protectedContext = context)
        assertEquals(1, calls.size); assertEquals(301, result.status); assertEquals(read.url, result.finalUrl)
        assertEquals("${origin.canonical}/forum.php?mod=viewthread&tid=1&page=3#pid9", result.observedRedirect)
        val defaultPortCalls = mutableListOf<HostHttpRequest>()
        val defaultPortLocation = "https://WWW.WENKU8.NET:443/forum.php?mod=viewthread&tid=1&page=3#pid9"
        val defaultPortResult = gateway(defaultPortCalls, defaultPortLocation).request(observeGrant, read, protectedContext = context)
        assertEquals(1, defaultPortCalls.size); assertEquals(defaultPortLocation, defaultPortResult.observedRedirect)
        for (bad in listOf(arrayOf("https://other.example/forum.php?tid=1"), arrayOf("http://www.wenku8.net/forum.php?tid=1"),
            arrayOf("https://www.wenku8.net:8443/forum.php?tid=1"),
            arrayOf("https://user@www.wenku8.net/forum.php"), arrayOf("/a", "/b"))) {
            val badCalls = mutableListOf<HostHttpRequest>()
            assertEquals(HostNetworkError.REDIRECT_DISALLOWED, assertHostFailure { gateway(badCalls, *bad).request(observeGrant, read, protectedContext = context) }.error)
            assertEquals(1, badCalls.size)
        }
        // An ordinary native rule still never exposes or follows an undeclared Location.
        val follow = ProtectedSourceReadRule("forum.resolve", findpost, emptyList(), null)
        val followCalls = mutableListOf<HostHttpRequest>()
        assertHostFailure { gateway(followCalls, "/forum.php?mod=viewthread&tid=1&page=3").request(grant.copy(remoteAddPolicy = null,
            protectedReadRules = listOf(follow), protectedSurfaces = listOf(findpost)), read, protectedContext = ProtectedSourceRequestContext(follow, read, emptyList())) }
        assertEquals(1, followCalls.size)
    }
}
