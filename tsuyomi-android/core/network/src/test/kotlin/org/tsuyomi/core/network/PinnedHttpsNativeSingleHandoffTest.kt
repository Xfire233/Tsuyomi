/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

/** Real client HTTP exchanges over loopback JSSE TLS; no external DNS or website mutation. */
class PinnedHttpsNativeSingleHandoffTest {
    private val pins = listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)), InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4)))
    private val syntheticPins = listOf(InetAddress.getByName("198.18.0.1"), InetAddress.getByName("198.19.255.254"))
    private fun request(accept: suspend () -> Unit = {}) = HostHttpRequest(URI("https://localhost/favorite"), NetworkMethod.POST,
        mapOf("Cookie" to "sid=native", "Authorization" to "Bearer native-token", "User-Agent" to "exact-captured-UA",
            "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"), DecodeMode.UTF8,
        "book=book&csrf=native-token".encodeToByteArray(), URI("https://localhost/book/book"), 5_000, 1024, accept)

    @Test fun authenticatedPostUsesOnePinnedTlsConnectionAndAcceptsOnlyAtFirstHttpByte() = runBlocking {
        val accepted = AtomicInteger()
        LoopbackHostTls(onFirstHttpByte = { assertEquals(1, accepted.get()) }).use { tls ->
            val response = transport(tls).executeSingleHandoff(request {
                assertTrue(tls.tlsReady.get()); tls.assertNoHttp(); accepted.incrementAndGet()
            }, pins)
            assertEquals(200, response.status); assertEquals("ok", response.bytes.decodeToString())
            assertEquals(listOf("8.8.8.8" to 443), tls.dials.toList()); assertEquals(1, accepted.get())
            val raw = tls.recordedRequest()
            assertTrue(raw.startsWith("POST /favorite HTTP/1.1\r\n"))
            assertTrue(raw.contains("Host: localhost\r\n")); assertTrue(raw.contains("User-Agent: exact-captured-UA\r\n"))
            assertTrue(raw.contains("Authorization: Bearer native-token\r\n")); assertTrue(raw.contains("Cookie: sid=native\r\n"))
            assertTrue(raw.contains("Referer: https://localhost/book/book\r\n")); assertTrue(raw.endsWith("book=book&csrf=native-token"))
            assertEquals(1, Regex("POST /favorite").findAll(raw).count())
        }
    }

    @Test fun partialWriteIOExceptionNeverTriesSecondPinOrAcceptsAgain() = runBlocking {
        LoopbackHostTls().use { tls ->
            tls.failPartialWrite = true
            var accepts = 0
            rejected(HostNetworkError.TRANSPORT) { transport(tls).executeSingleHandoff(request { accepts++ }, pins) }
            assertEquals(1, tls.dials.size); assertEquals(1, accepts)
            assertTrue(tls.partialWriteBytes.get() > 0); tls.assertClosed()
        }
    }

    @Test fun firstPinConnectionFailureDoesNotDialSecondPinOrConsumeAction() = runBlocking {
        LoopbackHostTls().use { tls ->
            tls.onSocketStage = { if (it == "connect") throw IOException("Failed pinned dial") }
            var accepts = 0
            rejected(HostNetworkError.TRANSPORT) { transport(tls).executeSingleHandoff(request { accepts++ }, pins) }
            assertEquals(1, tls.dials.size); assertEquals(0, accepts)
        }
    }

    @Test fun everyAddressIsPubliclyVettedBeforeAnyConnectionOrAcceptance() = runBlocking {
        LoopbackHostTls().use { tls ->
            var accepts = 0
            rejected(HostNetworkError.DISALLOWED_ORIGIN) {
                transport(tls).executeSingleHandoff(request { accepts++ }, pins + InetAddress.getByName("10.0.0.1"))
            }
            assertEquals(0, tls.socketCreations.get()); assertEquals(0, accepts)
        }
    }

    @Test fun failedHostnameProofAndDeniedAcceptanceWriteZeroHttpBytes() = runBlocking {
        LoopbackHostTls().use { tls ->
            var accepts = 0
            rejected(HostNetworkError.TRANSPORT) {
                transport(tls).executeSingleHandoff(request { accepts++ }.copy(url = URI("https://other.example/favorite")), pins)
            }
            assertEquals(0, accepts); tls.assertNoHttp()
        }
        LoopbackHostTls().use { tls ->
            rejected(HostNetworkError.CANCELLED) {
                transport(tls).executeSingleHandoff(request { throw HostNetworkException(HostNetworkError.CANCELLED) }, pins)
            }
            tls.assertNoHttp(); tls.assertClosed()
        }
    }

    @Test fun cancellationAfterAcceptanceClosesActiveTlsAndNeverReplaysPost() = runBlocking {
        LoopbackHostTls(holdResponse = true).use { tls ->
            var accepts = 0
            val work = async { transport(tls).executeSingleHandoff(request { accepts++ }, pins) }
            withTimeout(5_000) { tls.requestReceived.await(); work.cancelAndJoin() }
            assertEquals(1, tls.dials.size); assertEquals(1, accepts); tls.assertClosed(); assertTrue(work.isCancelled)
            assertEquals(1, Regex("POST /favorite").findAll(tls.recordedRequest()).count())
        }
    }

    @Test fun nativeGetAcceptsHeadersDelayedBeyondFiveSecondsWithinFifteenSecondBudget() = runBlocking {
        val body = "complete delayed headers"
        val raw = "HTTP/1.1 200 OK\r\nX-Delayed: headers\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        LoopbackHostTls(raw, responseHeadersDelayMs = 6_000).use { tls ->
            var accepts = 0
            val response = transport(tls).executeSingleHandoff(request { accepts++ }.copy(
                method = NetworkMethod.GET, body = null, timeoutMs = 15_000), pins)
            assertEquals(200, response.status); assertEquals("headers", response.headers.first("x-delayed"))
            assertArrayEquals(body.encodeToByteArray(), response.bytes)
            assertEquals(1, accepts); assertEquals(listOf("8.8.8.8" to 443), tls.dials.toList())
            assertEquals(1, tls.connections.get()); assertEquals(1, tls.httpRequests.get()); tls.assertClosed()
        }
    }

    @Test fun nativeReadsReuseTlsAndReadmitEachCapturedRequest() = runBlocking {
        for (route in listOf("direct", "fake-ip", "pinned-fake-ip", "connect")) {
            LoopbackHostTls(keepAlive = true, tunnelProxy = route == "connect").use { tls ->
                val client = if (route == "connect") tls.client().newBuilder().proxy(loopbackProxy()).build() else tls.client()
                val pinned = PinnedHttpsHostTransport(client, resolveAddresses = { if (route == "fake-ip") syntheticPins else pins })
                val accepts = AtomicInteger()
                repeat(2) { index ->
                    val native = request { accepts.incrementAndGet() }.copy(method = NetworkMethod.GET, body = null,
                        headers = mapOf("Cookie" to "sid=request-$index"))
                    val response = if (route == "pinned-fake-ip") pinned.executeSingleHandoff(native, syntheticPins)
                        else pinned.executeSingleHandoff(native)
                    assertEquals(200, response.status)
                    assertEquals("ok", response.bytes.decodeToString())
                }
                assertEquals(route, 2, accepts.get())
                assertEquals(route, 2, tls.httpRequests.get())
                assertEquals(route, 1, tls.connections.get())
                assertEquals(route, 1, tls.dials.size)
                val raw = tls.recordedRequest()
                assertEquals(1, Regex("Cookie: sid=request-0").findAll(raw).count())
                assertEquals(1, Regex("Cookie: sid=request-1").findAll(raw).count())
                assertFalse(Regex("(?im)^Connection:[^\\r\\n]*\\bclose\\b").containsMatchIn(raw))
            }
        }
    }

    @Test fun lostReusedConnectionNeverAutomaticallyReplaysGetMutation() = runBlocking {
        LoopbackHostTls(keepAlive = true, closeOnReuse = true).use { tls ->
            val pinned = transport(tls)
            var accepted = 0
            val mutation = request { accepted++ }.copy(method = NetworkMethod.GET, body = null)
            assertEquals(200, pinned.executeSingleHandoff(mutation, pins).status)
            rejected(HostNetworkError.TRANSPORT) { pinned.executeSingleHandoff(mutation, pins) }
            assertEquals(2, accepted)
            assertEquals(1, tls.dials.size)
            assertEquals(1, tls.httpRequests.get())
        }
    }

    @Test fun http2NegotiatesAndReusesTlsForNativeGetAndPostAcrossConfiguredRoutes() = runBlocking {
        for (proxy in listOf(false, true)) LoopbackHostTls(http2 = true, tunnelProxy = proxy).use { tls ->
            val client = if (proxy) tls.client().newBuilder().proxySelector(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("proxy.example", 8888)))
                override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) = Unit
            }).build() else tls.client()
            val pinned = PinnedHttpsHostTransport(client, resolveAddresses = { syntheticPins })
            var accepted = 0
            for (method in listOf(NetworkMethod.GET, NetworkMethod.POST, NetworkMethod.GET)) {
                val response = pinned.executeSingleHandoff(request { accepted++ }.copy(method = method,
                    body = if (method == NetworkMethod.POST) "q=read".encodeToByteArray() else null), syntheticPins)
                assertEquals(200, response.status)
                assertEquals("ok", response.bytes.decodeToString())
            }
            assertEquals(3, accepted)
            assertEquals(3, tls.httpRequests.get())
            assertEquals(1, tls.connections.get())
            assertEquals(1, tls.dials.size)
            assertEquals(if (proxy) 1 else 0, tls.proxyRequests.get())
        }
    }

    @Test fun http2TimeoutClosesSocketSoNextReadDialsFreshConnection() = runBlocking {
        LoopbackHostTls(http2 = true, holdFirstResponse = true).use { tls ->
            val pinned = transport(tls)
            var accepted = 0
            val read = request { accepted++ }.copy(method = NetworkMethod.GET, body = null, timeoutMs = 400)
            rejected(HostNetworkError.TIMEOUT) { pinned.executeSingleHandoff(read, pins) }
            val retry = pinned.executeSingleHandoff(read.copy(timeoutMs = 5_000), pins)
            assertEquals(200, retry.status)
            assertEquals("ok", retry.bytes.decodeToString())
            assertEquals(2, accepted)
            assertEquals(2, tls.httpRequests.get())
            assertEquals(2, tls.connections.get())
            assertEquals(2, tls.dials.size)
        }
    }

    @Test fun http2DisconnectedMutationIsNotReplayedOnAnotherStreamOrConnection() = runBlocking {
        LoopbackHostTls(http2 = true, closeOnReuse = true).use { tls ->
            val pinned = transport(tls)
            var accepted = 0
            val mutation = request { accepted++ }.copy(method = NetworkMethod.GET, body = null)
            assertEquals(200, pinned.executeSingleHandoff(mutation, pins).status)
            rejected(HostNetworkError.TRANSPORT) { pinned.executeSingleHandoff(mutation, pins) }
            assertEquals(2, accepted)
            assertEquals(1, tls.httpRequests.get())
            assertEquals(1, tls.connections.get())
            assertEquals(1, tls.dials.size)
        }
    }

    @Test fun gzipResponseDecodesAndPreservesOrderedHeadersWithoutReplaying503() = runBlocking {
        val body = "{\"text\":\"" + "正文".repeat(120) + "\"}"
        val compressed = java.io.ByteArrayOutputStream().also { bytes ->
            java.util.zip.GZIPOutputStream(bytes).use { it.write(body.encodeToByteArray()) }
        }.toByteArray()
        val raw = "HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\n" +
            "Content-Length: ${compressed.size}\r\nRetry-After: 0\r\nSet-Cookie: a=1; Path=/\r\nSet-Cookie: b=2; Path=/\r\n" +
            "Connection: close\r\n\r\n" + compressed.toString(Charsets.ISO_8859_1)
        LoopbackHostTls(raw).use { tls ->
            var accepted = 0
            val response = transport(tls).executeSingleHandoff(request { accepted++ }, pins)
            assertEquals(503, response.status)
            assertEquals(body, response.bytes.decodeToString())
            assertNull(response.headers.first("content-encoding"))
            assertNull(response.headers.first("content-length"))
            assertEquals("0", response.headers.first("retry-after"))
            val cookies = mutableListOf<String>()
            response.headers.forEachValue("set-cookie", cookies::add)
            assertEquals(listOf("a=1; Path=/", "b=2; Path=/"), cookies)
            assertTrue(tls.recordedRequest().contains("Accept-Encoding: gzip\r\n"))
            assertEquals(1, accepted)
            assertEquals(1, tls.httpRequests.get())
        }
    }

    @Test fun gzipExpansionCannotExceedDecodedLimitWithFixedOrChunkedFraming() = runBlocking {
        val compressed = java.io.ByteArrayOutputStream().also { bytes ->
            java.util.zip.GZIPOutputStream(bytes).use { it.write("a".repeat(16_384).encodeToByteArray()) }
        }.toByteArray()
        assertTrue(compressed.size < 1024)
        for (chunked in listOf(false, true)) {
            val encoded = compressed.toString(Charsets.ISO_8859_1)
            val framing = if (chunked) "Transfer-Encoding: chunked\r\n" else "Content-Length: ${compressed.size}\r\n"
            val wireBody = if (chunked) "${compressed.size.toString(16)}\r\n$encoded\r\n0\r\n\r\n" else encoded
            LoopbackHostTls("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\n${framing}Connection: close\r\n\r\n$wireBody").use { tls ->
                rejected(HostNetworkError.RESPONSE_LIMIT) { transport(tls).executeSingleHandoff(request(), pins) }
                assertEquals(1, tls.httpRequests.get())
            }
        }
    }

    @Test fun corruptOrTruncatedGzipNeverPublishesPartialContentOrReplays() = runBlocking {
        val compressed = java.io.ByteArrayOutputStream().also { bytes ->
            java.util.zip.GZIPOutputStream(bytes).use { it.write("bounded body".encodeToByteArray()) }
        }.toByteArray()
        val corrupt = compressed.copyOf().also { it[it.size - 8] = (it[it.size - 8].toInt() xor 1).toByte() }
        val truncated = compressed.copyOf(compressed.size - 4)
        for ((bytes, declared) in listOf(corrupt to corrupt.size, truncated to truncated.size, truncated to compressed.size)) {
            val raw = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: $declared\r\nConnection: close\r\n\r\n" +
                bytes.toString(Charsets.ISO_8859_1)
            LoopbackHostTls(raw).use { tls ->
                rejected(HostNetworkError.TRANSPORT) { transport(tls).executeSingleHandoff(request(), pins) }
                assertEquals(1, tls.httpRequests.get())
                assertEquals(1, tls.connections.get())
            }
        }
    }

    @Test fun nativeGetAcceptsBodyDelayedBeyondFiveSecondsWithinFifteenSecondBudget() = runBlocking {
        val body = "complete delayed body"
        val raw = "HTTP/1.1 200 OK\r\nX-Delayed: body\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        LoopbackHostTls(raw, responseBodyDelayMs = 6_000).use { tls ->
            var accepts = 0
            val headersReceived = AtomicInteger()
            tls.onResponseHeaders = { headersReceived.incrementAndGet() }
            val response = transport(tls).executeSingleHandoff(request { accepts++ }.copy(
                method = NetworkMethod.GET, body = null, timeoutMs = 15_000), pins)
            assertEquals(1, headersReceived.get())
            assertEquals(200, response.status); assertEquals("body", response.headers.first("x-delayed"))
            assertArrayEquals(body.encodeToByteArray(), response.bytes)
            assertEquals(1, accepts); assertEquals(listOf("8.8.8.8" to 443), tls.dials.toList())
            assertEquals(1, tls.connections.get()); assertEquals(1, tls.httpRequests.get()); tls.assertClosed()
        }
    }

    @Test fun totalRequestDeadlineClosesHeldResponseAfterRequestReceived() = runBlocking {
        LoopbackHostTls(holdResponse = true).use { tls ->
            var accepts = 0
            val work = async {
                try {
                    transport(tls).executeSingleHandoff(request { accepts++ }.copy(
                        method = NetworkMethod.GET, body = null, timeoutMs = 2_000), pins)
                    throw AssertionError("Held response completed without a deadline")
                } catch (failure: HostNetworkException) { failure }
            }
            val failure = withTimeout(4_000) { tls.requestReceived.await(); work.await() }
            assertEquals(HostNetworkError.TIMEOUT, failure.error); currentCoroutineContext().ensureActive()
            assertEquals(1, accepts); assertEquals(listOf("8.8.8.8" to 443), tls.dials.toList())
            assertEquals(1, tls.connections.get()); assertEquals(1, tls.httpRequests.get()); tls.assertClosed()
        }
    }

    @Test fun nativeGetOmitsUndeclaredAcceptAndPreservesClosedNoBodyGrammar() = runBlocking {
        LoopbackHostTls().use { tls ->
            val pinned = transport(tls)
            pinned.executeSingleHandoff(request().copy(method = NetworkMethod.GET, body = null, headers = emptyMap()), pins)
            val raw = tls.recordedRequest()
            assertTrue(raw.startsWith("GET /favorite HTTP/1.1")); assertFalse(raw.contains("Accept:")); assertFalse(raw.contains("Content-Length:"))
            assertFalse(Regex("(?im)^User-Agent:").containsMatchIn(raw))
            rejected(HostNetworkError.INVALID_REQUEST) { pinned.executeSingleHandoff(request().copy(method = NetworkMethod.GET), pins) }
        }
    }

    @Test fun malformedOriginHeadersBodyAndReferrerNeverReachDialer() = runBlocking {
        LoopbackHostTls().use { tls ->
            var resolutions = 0; var accepts = 0
            val pinned = PinnedHttpsHostTransport(tls.client(), resolveAddresses = { resolutions++; pins })
            val invalid = listOf(request().copy(url = URI("http://localhost/favorite")), request().copy(url = URI("https://user@localhost/favorite")),
                request().copy(url = URI("https://localhost/a%2Fb")), request().copy(referrer = URI("https:opaque")),
                request().copy(headers = mapOf("Host" to "other.example")), request().copy(headers = mapOf("X-CSRF" to "token\r\ninjected")),
                request().copy(headers = mapOf("X-CSRF" to "a", "x-csrf" to "b")), request().copy(body = ByteArray(65537)), request().copy(nativeAcceptance = null))
            invalid.forEach { value ->
                try { pinned.executeSingleHandoff(value, pins); fail("Malformed native request dialed") } catch (_: HostNetworkException) { }
            }
            // UA, Authorization and legacy Cookie values share the same printable-ASCII admission.
            // A Latin-1 credential must be rejected, never silently re-encoded by the client.
            val nonAsciiCredential = request { accepts++ }.copy(headers = request().headers + ("Authorization" to "Bearer caf\u00e9"))
            rejected(HostNetworkError.HEADER_DISALLOWED) { pinned.executeSingleHandoff(nonAsciiCredential) }
            assertEquals(0, resolutions); assertEquals(0, accepts)
            assertEquals(0, tls.socketCreations.get())
        }
    }

    @Test fun protectedUpdateRetirementDuringTlsWritesZeroHttpBytesAndNeverUsesOrdinaryTransport() = runBlocking {
        for (retirement in listOf("package", "grant", "credentials", "cancel")) LoopbackHostTls().use { tls ->
            var currentPackage = "package-a"; var currentGrant = "grant-a"; var currentCredentials = "credentials-a"
            val requestingJob = java.util.concurrent.atomic.AtomicReference<Job>()
            tls.onTls = {
                when (retirement) {
                    "package" -> currentPackage = "package-b"
                    "grant" -> currentGrant = "grant-b"
                    "credentials" -> currentCredentials = "credentials-b"
                    "cancel" -> requestingJob.get().cancel()
                }
            }
            val fixture = updateGateway(transport(tls))
            fixture.gateway.importSourceCookies(fixture.grant, fixture.origin, "sid=captured-private-session",
                listOf("sid=captured-private-session; Path=/; Secure"))
            val work = async {
                requestingJob.set(currentCoroutineContext().job)
                fixture.gateway.request(fixture.grant, fixture.read, protectedContext = fixture.context, admission = {
                    if (currentPackage != "package-a" || currentGrant != "grant-a" || currentCredentials != "credentials-a") {
                        throw CancellationException("Native update authority retired")
                    }
                })
            }
            cancelled { work.await() }; tls.assertNoHttp(); tls.assertClosed()
        }
    }

    @Test fun physicalUpdateAdmissionPreservesTheHostFailureWithoutWritingHttpBytes() = runBlocking {
        LoopbackHostTls().use { tls ->
            var exportsAvailable = true
            val hostFailure = IllegalStateException("Required own-data export retired")
            tls.onTls = { exportsAvailable = false }
            val fixture = updateGateway(transport(tls))
            try {
                fixture.gateway.request(fixture.grant, fixture.read, protectedContext = fixture.context, admission = {
                    if (!exportsAvailable) throw hostFailure
                })
                fail("Physical acceptance ignored missing exports")
            } catch (failure: IllegalStateException) { assertSame(hostFailure, failure) }
            tls.assertNoHttp(); tls.assertClosed()
        }
    }

    @Test fun hostnameFakeIpDnsAllowsOneTlsVerifiedGetAndAcceptanceWithoutApproval() = runBlocking {
        val accepts = AtomicInteger()
        LoopbackHostTls(onFirstHttpByte = { assertEquals(1, accepts.get()) }).use { tls ->
            val pinned = PinnedHttpsHostTransport(tls.client(), resolveAddresses = { syntheticPins + pins })
            val native = request { assertTrue(tls.tlsReady.get()); tls.assertNoHttp(); accepts.incrementAndGet() }
                .copy(method = NetworkMethod.GET, body = null)
            val result = pinned.executeSingleHandoff(native)
            assertEquals("ok", result.bytes.decodeToString()); assertEquals(listOf("198.18.0.1" to 443), tls.dials.toList())
            assertEquals(1, Regex("GET /favorite HTTP/1.1").findAll(tls.recordedRequest()).count()); assertEquals(1, accepts.get())
        }
    }

    @Test fun selectedConnectProxyResolvesOnlyItsNextHopForNativeOrdinaryAndPublicMedia() = runBlocking {
        for (mode in listOf("native", "ordinary", "media")) LoopbackHostTls(tunnelProxy = true).use { tls ->
            var selections = 0; var accepts = 0
            val lookups = mutableListOf<String>()
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.invalid", 8080))
            val client = tls.client().newBuilder().proxySelector(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    assertEquals("localhost", uri.host); selections++
                    return listOf(proxy, Proxy.NO_PROXY)
                }
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
            }).dns { host ->
                lookups += host
                assertEquals("Origin must not require local DNS for CONNECT", "proxy.invalid", host)
                listOf(InetAddress.getByName("127.0.0.1"))
            }.build()
            val pinned = PinnedHttpsHostTransport(client)
            val response = when (mode) {
                "native" -> pinned.executeSingleHandoff(request {
                    assertTrue(tls.tlsReady.get()); tls.assertNoHttp(); accepts++
                })
                "ordinary" -> pinned.execute(request().copy(method = NetworkMethod.GET, body = null, nativeAcceptance = null))
                else -> pinned.executePublicResource(request().copy(method = NetworkMethod.GET, body = null, headers = emptyMap(), referrer = null,
                    nativeAcceptance = null))
            }
            assertEquals(200, response.status); assertEquals(1, selections)
            assertEquals(listOf("proxy.invalid"), lookups)
            assertEquals(listOf("127.0.0.1" to 8080), tls.dials.toList())
            assertEquals(1, tls.proxyRequests.get()); assertEquals(1, tls.httpRequests.get())
            assertEquals(if (mode == "native") 1 else 0, accepts)
            val connect = tls.recordedConnect()
            assertTrue(connect.startsWith("CONNECT localhost:443 HTTP/1.1\r\n"))
            assertFalse(connect.contains("sid=native")); assertFalse(connect.contains("native-token")); assertFalse(connect.contains("exact-captured-UA"))
            assertTrue(tls.recordedRequest().contains("Host: localhost\r\n"))
        }
    }

    @Test fun fixedConnectProxyStillRequiresOriginalHostnameAndTrustedCertificateBeforeAcceptance() = runBlocking {
        for (untrusted in listOf(false, true)) LoopbackHostTls(tunnelProxy = true).use { tls ->
            var accepts = 0
            val client = tls.client(trusted = !untrusted).newBuilder().proxy(loopbackProxy())
                .dns { throw AssertionError("CONNECT attempted origin DNS") }.build()
            rejected(HostNetworkError.TRANSPORT) {
                PinnedHttpsHostTransport(client).executeSingleHandoff(request { accepts++ }.copy(
                    url = URI(if (untrusted) "https://localhost/favorite" else "https://other.example/favorite")))
            }
            assertEquals(1, tls.dials.size); assertEquals(1, tls.proxyRequests.get()); assertEquals(0, accepts)
            tls.assertNoHttp(); tls.assertClosed()
        }
    }

    @Test fun proxyAuthenticationRefusalNeverReplaysConnectOrFallsBackToDirectSource() = runBlocking {
        LoopbackHostTls(tunnelProxy = true,
            proxyResponse = "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=fixture\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").use { tls ->
            var accepts = 0
            val client = tls.client().newBuilder().proxySelector(object : ProxySelector() {
                override fun select(uri: URI) = listOf(loopbackProxy(), Proxy.NO_PROXY)
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
            }).dns { throw AssertionError("Proxy failure fell back to origin DNS") }.build()
            rejected(HostNetworkError.TRANSPORT) { PinnedHttpsHostTransport(client).executeSingleHandoff(request { accepts++ }) }
            assertEquals(1, tls.dials.size); assertEquals(1, tls.proxyRequests.get()); assertEquals(0, accepts)
            tls.assertNoHttp(); tls.assertClosed()
        }
    }

    @Test fun selectedProxyDoesNotAdmitPrivateOrSyntheticLiteralOrigins() = runBlocking {
        LoopbackHostTls(tunnelProxy = true).use { tls ->
            val client = tls.client().newBuilder().proxy(loopbackProxy()).dns { throw AssertionError("Literal target resolved") }.build()
            var accepts = 0
            for (host in listOf("198.18.0.1", "198.19.255.254", "10.0.0.1", "127.0.0.1", "[::1]")) {
                rejected(HostNetworkError.DISALLOWED_ORIGIN) {
                    PinnedHttpsHostTransport(client).executeSingleHandoff(request { accepts++ }.copy(url = URI("https://$host/favorite")))
                }
            }
            assertEquals(0, tls.dials.size); assertEquals(0, tls.proxyRequests.get()); assertEquals(0, accepts)
        }
    }

    @Test fun failedSelectedProxyDialNeverTriesAnotherProxyOrDirectOrigin() = runBlocking {
        LoopbackHostTls(tunnelProxy = true).use { tls ->
            tls.onSocketStage = { if (it == "connect") throw IOException("Configured proxy unavailable") }
            var accepts = 0
            val second = Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByName("127.0.0.2"), 8081))
            val client = tls.client().newBuilder().proxySelector(object : ProxySelector() {
                override fun select(uri: URI) = listOf(loopbackProxy(), second, Proxy.NO_PROXY)
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
            }).dns { throw AssertionError("Failed proxy dial fell back to origin DNS") }.build()
            rejected(HostNetworkError.TRANSPORT) { PinnedHttpsHostTransport(client).executeSingleHandoff(request { accepts++ }) }
            assertEquals(listOf("127.0.0.1" to 8080), tls.dials.toList())
            assertEquals(0, tls.proxyRequests.get()); assertEquals(0, accepts); tls.assertNoHttp()
        }
    }

    @Test fun proxyAndOriginSharingHostnameStillUseProxyNextHopInsteadOfOriginPins() = runBlocking {
        LoopbackHostTls(tunnelProxy = true).use { tls ->
            var lookups = 0
            val client = tls.client().newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("localhost", 8080)))
                .dns { host -> assertEquals("localhost", host); lookups++; listOf(InetAddress.getByName("127.0.0.1")) }.build()
            val response = PinnedHttpsHostTransport(client).executeSingleHandoff(request(), pins)
            assertEquals(200, response.status); assertEquals(1, lookups)
            assertEquals(listOf("127.0.0.1" to 8080), tls.dials.toList())
            assertEquals(1, tls.proxyRequests.get()); assertEquals(1, tls.httpRequests.get())
        }
    }

    @Test fun directFirstRouteRejectsMixedOriginDnsEvenWhenLaterProxySharesOriginHostname() = runBlocking {
        LoopbackHostTls().use { tls ->
            var selections = 0; var lookups = 0; var accepts = 0
            val laterProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("localhost", 8080))
            val client = tls.client().newBuilder().proxySelector(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    assertEquals("localhost", uri.host); selections++
                    return listOf(Proxy.NO_PROXY, laterProxy)
                }
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
            }).dns { host ->
                assertEquals("localhost", host); lookups++
                listOf(pins.first(), InetAddress.getByName("10.0.0.1"))
            }.build()
            rejected(HostNetworkError.DISALLOWED_ORIGIN) {
                PinnedHttpsHostTransport(client).executeSingleHandoff(request { accepts++ })
            }
            assertEquals(1, selections); assertEquals(1, lookups)
            assertEquals(0, tls.socketCreations.get()); assertEquals(0, tls.dials.size)
            assertEquals(0, accepts); assertEquals(0, tls.httpRequests.get()); tls.assertNoHttp()
        }
    }

    @Test fun fakeIpNeverAdmitsOtherReservedAnswersOrMixedPrivateDns() = runBlocking {
        LoopbackHostTls().use { tls ->
            val pinned = transport(tls)
            val forbidden = listOf("0.0.0.0", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.0.1", "172.16.0.1",
                "192.0.0.1", "192.0.2.1", "192.88.99.1", "192.168.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1",
                "240.0.0.1", "::1", "fc00::1", "2001:db8::1", "64:ff9b::808:808")
            for (address in forbidden) {
                val private = InetAddress.getByName(address)
                for (answers in listOf(listOf(private), syntheticPins + private, listOf(private) + syntheticPins)) {
                    rejected(HostNetworkError.DISALLOWED_ORIGIN) { pinned.executeSingleHandoff(request(), answers) }
                }
            }
            assertEquals(0, tls.socketCreations.get())
        }
    }

    @Test fun fakeIpNeverAdmitsSyntheticOrPrivateLiteralTargetsOrNoncanonicalDnsHosts() = runBlocking {
        LoopbackHostTls().use { tls ->
            for (host in listOf("198.18.0.1", "198.19.255.254", "10.0.0.1", "[::1]", "localhost.")) {
                rejected(HostNetworkError.DISALLOWED_ORIGIN) {
                    transport(tls).executeSingleHandoff(request().copy(url = URI("https://$host/favorite")), syntheticPins)
                }
            }
            assertEquals(0, tls.socketCreations.get())
        }
    }

    @Test fun fakeIpDoesNotRelaxHostnameOrTlsTrustAndNeverTriesSecondAddress() = runBlocking {
        for (untrusted in listOf(false, true)) LoopbackHostTls().use { tls ->
            var accepts = 0
            val pinned = PinnedHttpsHostTransport(tls.client(trusted = !untrusted))
            rejected(HostNetworkError.TRANSPORT) {
                pinned.executeSingleHandoff(request { accepts++ }.copy(
                    url = URI(if (untrusted) "https://localhost/favorite" else "https://other.example/favorite")), syntheticPins)
            }
            assertEquals(1, tls.dials.size); assertEquals(0, accepts); tls.assertNoHttp(); tls.assertClosed()
        }
    }

    @Test fun failedFakeIpDialAndPartialWriteNeverTryAnotherSyntheticOrPublicPin() = runBlocking {
        for (failDial in listOf(false, true)) LoopbackHostTls().use { tls ->
            tls.failPartialWrite = !failDial
            if (failDial) tls.onSocketStage = { if (it == "connect") throw IOException("Failed synthetic dial") }
            var accepts = 0
            rejected(HostNetworkError.TRANSPORT) {
                transport(tls).executeSingleHandoff(request { accepts++ }, syntheticPins + pins)
            }
            assertEquals(1, tls.dials.size); assertEquals(if (failDial) 0 else 1, accepts)
            assertEquals(!failDial, tls.partialWriteBytes.get() > 0)
        }
    }

    @Test fun ownerCancellationDuringSuspendedFakeIpAcceptanceWritesNoHttp() = runBlocking {
        LoopbackHostTls().use { tls ->
            val entered = CompletableDeferred<Unit>()
            val work = async {
                transport(tls).executeSingleHandoff(request { entered.complete(Unit); awaitCancellation() }, syntheticPins)
            }
            withTimeout(5_000) { entered.await(); work.cancelAndJoin() }
            tls.assertNoHttp(); tls.assertClosed(); currentCoroutineContext().ensureActive()
        }
    }

    @Test fun ownerCancellationInterruptsFakeIpDnsBeforeAnySocket() = runBlocking {
        LoopbackHostTls().use { tls ->
            val entered = CompletableDeferred<Unit>(); val released = CountDownLatch(1); val stopped = CompletableDeferred<Unit>()
            val pinned = PinnedHttpsHostTransport(tls.client(), resolveAddresses = {
                entered.complete(Unit)
                try { released.await(); syntheticPins } finally { stopped.complete(Unit) }
            })
            val work = async { pinned.executeSingleHandoff(request().copy(timeoutMs = 10_000)) }
            try {
                withTimeout(5_000) { entered.await(); work.cancelAndJoin() }
                assertEquals(0, tls.socketCreations.get()); currentCoroutineContext().ensureActive()
            } finally { released.countDown() }
            withTimeout(5_000) { stopped.await() }
        }
    }

    @Test fun deadlineInterruptsOriginDnsWithoutDialOrAcceptance() = runBlocking {
        LoopbackHostTls().use { tls ->
            val entered = CompletableDeferred<Unit>(); val release = CountDownLatch(1); val stopped = CompletableDeferred<Unit>()
            var accepts = 0
            val pinned = PinnedHttpsHostTransport(tls.client(), resolveAddresses = {
                entered.complete(Unit)
                try { release.await(); syntheticPins } finally { stopped.complete(Unit) }
            })
            try {
                withTimeout(5_000) {
                    rejected(HostNetworkError.TIMEOUT) { pinned.executeSingleHandoff(request { accepts++ }.copy(timeoutMs = 2_000)) }
                }
                assertTrue(entered.isCompleted); assertEquals(0, accepts); assertEquals(0, tls.socketCreations.get())
                currentCoroutineContext().ensureActive()
            } finally { release.countDown() }
            withTimeout(5_000) { stopped.await() }
        }
    }

    @Test fun ownerCancellationClosesBlockedFakeIpConnectTlsSendAndReadWithoutCancellingSiblings() = runBlocking {
        for (stage in listOf("connect", "tls", "send", "read")) LoopbackHostTls(holdResponse = true).use { tls ->
            val entered = CompletableDeferred<Unit>(); var accepts = 0
            tls.onSocketStage = {
                if (it == stage) { entered.complete(Unit); tls.closed.await(); throw IOException("Retired socket") }
            }
            val unrelated = async { yield(); "unrelated" }
            val work = async { transport(tls).executeSingleHandoff(request { accepts++ }.copy(timeoutMs = 10_000), syntheticPins + pins) }
            withTimeout(5_000) { entered.await(); work.cancelAndJoin() }
            assertEquals("unrelated", unrelated.await()); currentCoroutineContext().ensureActive()
            assertEquals(1, tls.dials.size); assertEquals(if (stage in listOf("send", "read")) 1 else 0, accepts); tls.assertClosed()
            if (stage != "read") tls.assertNoHttp()
        }
    }

    @Test fun ownerCancellationClosesFakeIpIoWithoutCancellingSiblingRequests() = runBlocking {
        LoopbackHostTls(holdResponse = true).use { tls ->
            val work = async { transport(tls).executeSingleHandoff(request().copy(timeoutMs = 10_000), syntheticPins) }
            withTimeout(5_000) { tls.requestReceived.await(); work.cancelAndJoin() }
            tls.assertClosed(); currentCoroutineContext().ensureActive()
        }
        LoopbackHostTls().use { tls ->
            val sibling = async { transport(tls).executeSingleHandoff(request(), syntheticPins) }
            assertEquals("ok", sibling.await().bytes.decodeToString())
        }
    }

    @Test fun deadlineCancelsSuspendedAcceptanceWithTypedTimeoutWithoutHttpOrCallerCancellation() = runBlocking {
        LoopbackHostTls().use { tls ->
            val entered = CompletableDeferred<Unit>(); val released = CompletableDeferred<Unit>()
            val sibling = async { released.await(); "unrelated" }
            val work = async {
                try {
                    transport(tls).executeSingleHandoff(request { entered.complete(Unit); awaitCancellation() }.copy(timeoutMs = 2_000), syntheticPins)
                    throw AssertionError("Expired acceptance returned a response")
                } catch (failure: HostNetworkException) { failure }
            }
            val failure = withTimeout(5_000) { entered.await(); work.await() }
            assertEquals(HostNetworkError.TIMEOUT, failure.error); assertEquals(1, tls.dials.size); tls.assertNoHttp(); tls.assertClosed()
            currentCoroutineContext().ensureActive(); assertTrue(sibling.isActive)
            released.complete(Unit); assertEquals("unrelated", sibling.await())
        }
    }

    @Test fun monotonicDeadlineChecksPreventLateTlsAcceptanceAndHttp() = runBlocking {
        for (stage in listOf("connect", "handshake", "acceptance")) LoopbackHostTls().use { tls ->
            val time = AtomicLong(); var accepts = 0
            if (stage == "connect") tls.onSocketStage = { if (it == "connect") time.set(5_000_000_000L) }
            if (stage == "handshake") tls.onTls = { time.set(5_000_000_000L) }
            val pinned = PinnedHttpsHostTransport(tls.client(), nanoTime = time::get)
            rejected(HostNetworkError.TIMEOUT) {
                pinned.executeSingleHandoff(request { accepts++; time.set(5_000_000_000L) }, syntheticPins + pins)
            }
            assertEquals(1, tls.dials.size); assertEquals(if (stage == "acceptance") 1 else 0, accepts)
            tls.assertNoHttp(); tls.assertClosed(); currentCoroutineContext().ensureActive()
        }
    }

    @Test fun explicitOwnerCancellationWinsOverDeadlineAndLeavesCallerActive() = runBlocking {
        LoopbackHostTls().use { tls ->
            val entered = CompletableDeferred<Unit>(); val time = AtomicLong()
            val pinned = PinnedHttpsHostTransport(tls.client(), nanoTime = time::get)
            val work = async {
                pinned.executeSingleHandoff(request { entered.complete(Unit); awaitCancellation() }, syntheticPins)
            }
            withTimeout(5_000) {
                entered.await(); work.cancel(); time.set(5_000_000_000L); cancelled { work.await() }
            }
            tls.assertNoHttp(); tls.assertClosed(); currentCoroutineContext().ensureActive()
        }
    }

    @Test fun suspendedGatewayAdmissionKeepsTypedDeadlineForNativeTransactionsAndReads() = runBlocking {
        for (transaction in listOf(false, true)) LoopbackHostTls().use { tls ->
            val entered = CompletableDeferred<Unit>(); var mutationAccepts = 0; var nativeAttempts = 0
            val pinned = transport(tls)
            val origin = HttpsOrigin("https://localhost")
            val writeSurface = ProtectedSourceSurface(origin, listOf("write", null)); val readSurface = ProtectedSourceSurface(origin, listOf("detail", null))
            val mutation = ProtectedSourceNativeRule(writeSurface, NetworkMethod.POST, null, emptyList(), emptySet(), true)
            val rule = ProtectedSourceReadRule("update.check", readSurface, emptyList(), null, "text/html")
            val grant = SourceNetworkGrant("fixture.deadline", "1", setOf(origin), SourceCookieMode.NONE, emptySet(),
                maxConcurrentRequests = 1, requestTimeoutMs = 2_000, maxResponseBytes = 1_024,
                protectedReadRules = listOf(rule), protectedSurfaces = listOf(writeSurface, readSurface), protectedNativeRules = listOf(mutation))
            val gateway = HostNetworkGateway(HostHttpTransport { throw AssertionError("Ordinary native fallback") },
                nativeSingleHandoff = HostNativeSingleHandoffTransport { captured ->
                    nativeAttempts++; pinned.executeSingleHandoff(captured, syntheticPins)
                })
            val admission: suspend () -> Unit = { if (tls.tlsReady.get()) { entered.complete(Unit); awaitCancellation() } }
            val work = async {
                try {
                    if (transaction) gateway.protectedTransaction(grant, admission) { session ->
                        session.request(mutation, "https://localhost/write/book", emptyMap(), null, null, DecodeMode.UTF8, null, emptyList()) { mutationAccepts++ }
                    } else {
                        val read = SourceNetworkRequest("https://localhost/detail/book", NetworkMethod.GET,
                            headers = mapOf("Accept" to "text/html"), decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
                        gateway.request(grant, read, protectedContext = ProtectedSourceRequestContext(rule, read, emptyList()), admission = admission)
                    }
                    throw AssertionError("Expired gateway admission returned success")
                } catch (failure: HostNetworkException) { failure }
            }
            val failure = withTimeout(5_000) { entered.await(); work.await() }
            assertEquals(HostNetworkError.TIMEOUT, failure.error); assertEquals(1, nativeAttempts); assertEquals(0, mutationAccepts)
            tls.assertNoHttp(); tls.assertClosed(); currentCoroutineContext().ensureActive()
            withTimeout(5_000) { gateway.protectedTransaction(grant, {}) { } }
        }
    }

    @Test fun serviceUnavailableRetryAfterZeroReturnsOriginalResponseWithoutReplayingNativePost() = runBlocking {
        val raw = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nSet-Cookie: first=one; Path=/\r\nSet-Cookie: second=two; Path=/\r\nContent-Length: 4\r\nConnection: close\r\n\r\nbusy"
        LoopbackHostTls(raw).use { tls ->
            var accepts = 0
            val response = transport(tls).executeSingleHandoff(request { accepts++ }, pins)
            assertEquals(503, response.status); assertEquals("busy", response.bytes.decodeToString())
            assertEquals("0", response.headers.first("retry-after"))
            val cookies = mutableListOf<String>(); response.headers.forEachValue("set-cookie", cookies::add)
            assertEquals(listOf("first=one; Path=/", "second=two; Path=/"), cookies)
            assertEquals(1, accepts); assertEquals(1, tls.dials.size); assertEquals(1, tls.httpRequests.get())
            assertEquals(1, Regex("POST /favorite HTTP/1.1").findAll(tls.recordedRequest()).count())
        }
    }

    @Test fun reusedSyntheticRouteStillRejectsChangedPrivatePinsBeforeAcceptance() = runBlocking {
        LoopbackHostTls(keepAlive = true).use { tls ->
            val pinned = transport(tls)
            var accepts = 0
            val native = request { accepts++ }.copy(method = NetworkMethod.GET, body = null)
            repeat(2) { assertEquals(200, pinned.executeSingleHandoff(native, syntheticPins).status) }
            assertEquals(1, tls.dials.size)
            assertEquals(2, accepts)
            rejected(HostNetworkError.DISALLOWED_ORIGIN) {
                pinned.executeSingleHandoff(native, syntheticPins + InetAddress.getByName("10.0.0.1"))
            }
            assertEquals(1, tls.dials.size)
            assertEquals(2, tls.httpRequests.get())
            assertEquals(2, accepts)
        }
    }

    @Test fun capturedHomeOrdinaryAndMediaShareFakeIpRoutingWithoutCookieCustody() = runBlocking {
        LoopbackHostTls("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok").use { tls ->
            var answers = syntheticPins
            val pinned = PinnedHttpsHostTransport(tls.client(), resolveAddresses = { host ->
                assertEquals("localhost", host)
                answers
            })
            val origin = HttpsOrigin("https://localhost")
            val surface = ProtectedSourceSurface(origin, listOf("list-21", "1.html"))
            val rule = ProtectedSourceReadRule("home.read", surface, emptyList(), null, "text/html")
            val grant = SourceNetworkGrant("fixture.home", "1", setOf(origin), SourceCookieMode.NONE, emptySet(),
                maxConcurrentRequests = 1, requestTimeoutMs = 5_000, maxResponseBytes = 1_024,
                protectedReadRules = listOf(rule), protectedSurfaces = listOf(surface))
            val read = SourceNetworkRequest("https://localhost/list-21/1.html", NetworkMethod.GET,
                headers = mapOf("Accept" to "text/html"), decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
            val context = ProtectedSourceRequestContext(rule, read, emptyList())
            var nativeCalls = 0; var ordinaryCalls = 0; var accepted = 0
            val gateway = HostNetworkGateway(HostHttpTransport { captured -> ordinaryCalls++; pinned.execute(captured) },
                nativeSingleHandoff = HostNativeSingleHandoffTransport { captured -> nativeCalls++; pinned.executeSingleHandoff(captured) })
            val admission: suspend () -> Unit = {
                if (tls.tlsReady.get() && accepted == 0) { tls.assertNoHttp(); accepted++ }
            }
            answers = syntheticPins + InetAddress.getByName("10.0.0.1")
            rejected(HostNetworkError.DISALLOWED_ORIGIN) {
                gateway.request(grant, read, protectedContext = context, admission = admission)
            }
            assertEquals(0, tls.socketCreations.get())
            answers = syntheticPins
            val page = gateway.request(grant, read, protectedContext = context, admission = admission)
            assertEquals(200, page.status); assertEquals(NetworkCacheState.BYPASSED, page.cacheState)
            assertEquals(1, accepted)
            assertEquals(200, gateway.request(grant, read.copy(url = "https://localhost/unreserved")).status)
            assertEquals("image/png", gateway.fetchMedia(grant, "https://localhost/image.png", null).contentType)
            assertEquals(3, tls.dials.size); assertEquals(3, tls.httpRequests.get())
            assertEquals(2, nativeCalls); assertEquals(2, ordinaryCalls)
        }
    }

    private data class UpdateGateway(val gateway: HostNetworkGateway, val grant: SourceNetworkGrant, val origin: HttpsOrigin,
        val read: SourceNetworkRequest, val context: ProtectedSourceRequestContext)

    private fun updateGateway(pinned: PinnedHttpsHostTransport): UpdateGateway {
        val origin = HttpsOrigin("https://localhost")
        val surface = ProtectedSourceSurface(origin, listOf("detail", null))
        val rule = ProtectedSourceReadRule("update.check", surface, emptyList(), null, "text/html")
        val grant = SourceNetworkGrant("fixture.update", "1", setOf(origin), SourceCookieMode.SOURCE_SCOPED,
            setOf(origin), maxConcurrentRequests = 1, requestTimeoutMs = 5_000, maxResponseBytes = 1_024,
            protectedReadRules = listOf(rule), protectedSurfaces = listOf(surface))
        val read = SourceNetworkRequest("https://localhost/detail/24680.html", NetworkMethod.GET,
            headers = mapOf("Accept" to "text/html"), decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
        val gateway = HostNetworkGateway(HostHttpTransport { throw AssertionError("Native update used ordinary transport") },
            nativeSingleHandoff = HostNativeSingleHandoffTransport { captured -> pinned.executeSingleHandoff(captured, pins) })
        return UpdateGateway(gateway, grant, origin, read, ProtectedSourceRequestContext(rule, read, emptyList()))
    }

    private fun loopbackProxy() = Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8080))

    private fun transport(tls: LoopbackHostTls) = PinnedHttpsHostTransport(tls.client(), resolveAddresses = { throw AssertionError("Unexpected DNS") })
    private suspend fun cancelled(block: suspend () -> Unit) {
        try { block(); fail("Expected cancellation") } catch (_: CancellationException) { }
    }
    private suspend fun rejected(error: HostNetworkError, block: suspend () -> Unit) {
        try { block(); fail("Expected $error") } catch (failure: HostNetworkException) { assertEquals(error, failure.error) }
    }
}
