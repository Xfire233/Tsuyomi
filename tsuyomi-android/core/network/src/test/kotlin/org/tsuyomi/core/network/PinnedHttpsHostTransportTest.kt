/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.security.KeyStore
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.NetworkMethod

class PinnedHttpsHostTransportTest {
    @Test
    fun conservative_address_policy_rejects_reserved_v4_and_transition_or_mapped_v6() {
        val nonPublicV4 = listOf("0.0.0.1", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.1.1",
            "172.16.0.1", "192.0.0.1", "192.0.2.1", "192.88.99.1", "192.168.1.1", "198.18.0.0",
            "198.18.0.1", "198.19.255.255", "198.51.100.1", "203.0.113.1", "224.0.0.1", "240.0.0.1")
        nonPublicV4.forEach { assertFalse(it, PublicInternetAddressPolicy.isPublicGlobalUnicast(InetAddress.getByName(it))) }
        assertTrue(PublicInternetAddressPolicy.isPublicGlobalUnicast(InetAddress.getByName("8.8.8.8")))
        assertTrue(PublicInternetAddressPolicy.isPublicGlobalUnicast(InetAddress.getByName("2001:4860:4860::8888")))
        listOf("2001::1", "2001:db8::1", "2002::1", "3ffe::1", "3fff::1", "64:ff9b::808:808").forEach {
            assertFalse(it, PublicInternetAddressPolicy.isPublicGlobalUnicast(InetAddress.getByName(it)))
        }
        val mapped = ByteArray(16).apply { this[10] = -1; this[11] = -1; this[12] = 8; this[13] = 8; this[14] = 8; this[15] = 8 }
        assertFalse(PublicInternetAddressPolicy.isPublicGlobalUnicast(Inet6Address.getByAddress(null, mapped, 0)))
    }

    @Test
    fun all_direct_dns_answers_are_validated_before_any_socket_is_created() = runBlocking {
        LoopbackHostTls().use { tls ->
            for (answers in listOf(listOf(publicPin(), InetAddress.getByName("10.0.0.1")), emptyList())) {
                val transport = PinnedHttpsHostTransport(tls.client(), resolveAddresses = { answers })
                assertNetworkError(HostNetworkError.DISALLOWED_ORIGIN) { transport.executePublicResource(request()) }
            }
            assertEquals(0, tls.socketCreations.get())
        }
    }

    @Test
    fun ordinary_and_media_hostname_fake_ip_use_tls_without_manual_approval() = runBlocking {
        for (media in listOf(false, true)) LoopbackHostTls().use { tls ->
            val fakeIp = InetAddress.getByName("198.18.0.1")
            val pinned = PinnedHttpsHostTransport(tls.client(), resolveAddresses = { listOf(fakeIp) })
            val response = if (media) pinned.executePublicResource(request()) else pinned.execute(request())
            assertEquals(200, response.status); assertEquals("ok", response.bytes.decodeToString())
            assertEquals(listOf("198.18.0.1" to 443), tls.dials.toList()); assertEquals(1, tls.httpRequests.get())
        }
    }

    @Test
    fun ordinary_and_media_reject_private_and_synthetic_literal_origins_before_any_dial() = runBlocking {
        for (media in listOf(false, true)) LoopbackHostTls().use { tls ->
            val pinned = PinnedHttpsHostTransport(tls.client(), resolveAddresses = { listOf(publicPin()) })
            for (host in listOf("198.18.0.1", "198.19.255.254", "10.0.0.1", "127.0.0.1", "[::1]")) {
                assertNetworkError(HostNetworkError.DISALLOWED_ORIGIN) {
                    if (media) pinned.executePublicResource(request("https://$host/image.png"))
                    else pinned.execute(request("https://$host/image.png"))
                }
            }
            assertEquals(0, tls.socketCreations.get())
        }
    }

    @Test
    fun ordinary_and_media_fake_ip_still_require_original_hostname_and_trusted_tls() = runBlocking {
        for (media in listOf(false, true)) for (untrusted in listOf(false, true)) LoopbackHostTls().use { tls ->
            val fakeIp = InetAddress.getByName("198.18.0.1")
            val pinned = PinnedHttpsHostTransport(tls.client(trusted = !untrusted), resolveAddresses = { listOf(fakeIp) })
            assertNetworkError(HostNetworkError.OFFLINE) {
                val input = request(if (untrusted) "https://localhost/image.png" else "https://other.example/image.png")
                if (media) pinned.executePublicResource(input) else pinned.execute(input)
            }
            assertEquals(1, tls.dials.size); tls.assertNoHttp(); tls.assertClosed()
        }
    }

    @Test
    fun the_socket_dialer_receives_only_the_approved_numeric_address_and_port() = runBlocking {
        LoopbackHostTls().use { tls ->
            val response = transport(tls).executePublicResource(request())
            assertEquals("ok", response.bytes.decodeToString())
            assertEquals(listOf("8.8.8.8" to 443), tls.dials.toList())
        }
    }

    @Test
    fun insecure_urls_and_credential_or_cookie_headers_are_rejected_before_dial() = runBlocking {
        LoopbackHostTls().use { tls ->
            val transport = transport(tls)
            listOf(request("http://localhost/image.png"), request("https://127.1/image.png"),
                request("https://localhost:8443/image.png"), request("https://user@localhost/image.png"),
                request(headers = mapOf("Cookie" to "sid=secret")),
                request(headers = mapOf("Authorization" to "Bearer secret"))).forEach { invalid ->
                assertTrue(runCatching { transport.executePublicResource(invalid) }.exceptionOrNull() is HostNetworkException)
            }
            assertEquals(0, tls.socketCreations.get())
        }
    }

    @Test
    fun rejects_ambiguous_final_framing_and_truncated_fixed_body() = runBlocking {
        for ((raw, error) in listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n" to HostNetworkError.TRANSPORT,
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nabc" to HostNetworkError.OFFLINE,
        )) LoopbackHostTls(raw).use { tls ->
            assertNetworkError(error) { transport(tls).executePublicResource(request()) }
        }
    }

    @Test
    fun response_body_failures_preserve_native_and_ordinary_error_contract() = runBlocking {
        for (native in listOf(false, true)) {
            for (failure in listOf(SSLException("Scripted TLS body failure"), IOException("Scripted body disconnect"),
                InterruptedIOException("Scripted body timeout"))) {
                LoopbackHostTls("HTTP/1.1 200 OK\r\nContent-Length: 8\r\nConnection: close\r\n\r\nabc").use { tls ->
                    val failedReads = AtomicInteger()
                    tls.onResponseHeaders = {
                        tls.onSocketStage = { stage ->
                            if (stage == "read") { failedReads.incrementAndGet(); throw failure }
                        }
                    }
                    val expected = when {
                        failure is InterruptedIOException -> HostNetworkError.TIMEOUT
                        native -> HostNetworkError.TRANSPORT
                        else -> HostNetworkError.OFFLINE
                    }
                    var accepts = 0
                    val pinned = transport(tls)
                    assertNetworkError(expected) {
                        if (native) pinned.executeSingleHandoff(request().copy(nativeAcceptance = { accepts++ }))
                        else pinned.executePublicResource(request())
                    }
                    assertTrue("Failure must occur after response headers", failedReads.get() > 0)
                    assertEquals(if (native) 1 else 0, accepts)
                    assertEquals(1, tls.dials.size); assertEquals(1, tls.httpRequests.get())
                    tls.assertClosed()
                }
            }
        }
    }

    @Test
    fun bounds_declared_and_chunked_bodies_and_rejects_incomplete_chunks() = runBlocking {
        for ((raw, error) in listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\ntest" to HostNetworkError.RESPONSE_LIMIT,
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\ntest\r\n0\r\n\r\n" to HostNetworkError.RESPONSE_LIMIT,
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nab" to HostNetworkError.OFFLINE,
        )) LoopbackHostTls(raw).use { tls ->
            assertNetworkError(error) {
                transport(tls).executePublicResource(request().copy(maxResponseBytes = 3))
            }
        }
    }

    @Test
    fun accepts_bounded_chunked_bytes_and_preserves_repeated_headers() = runBlocking {
        LoopbackHostTls("HTTP/1.1 200 OK\r\nX-Repeat: one\r\nX-Repeat: two\r\nTransfer-Encoding: chunked\r\n\r\n4\r\ntest\r\n0\r\n\r\n").use { tls ->
            val response = transport(tls).executePublicResource(request())
            assertArrayEquals("test".encodeToByteArray(), response.bytes)
            val repeated = mutableListOf<String>()
            response.headers.forEachValue("x-repeat", repeated::add)
            assertEquals(listOf("one", "two"), repeated)
        }
    }

    @Test
    fun service_unavailable_retry_after_zero_returns_original_response_without_replaying_get() = runBlocking {
        LoopbackHostTls("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nX-Original: retained\r\nContent-Length: 4\r\nConnection: close\r\n\r\nbusy").use { tls ->
            val response = transport(tls).executePublicResource(request())
            assertEquals(503, response.status); assertEquals("busy", response.bytes.decodeToString())
            assertEquals("0", response.headers.first("retry-after")); assertEquals("retained", response.headers.first("x-original"))
            assertEquals(1, tls.dials.size); assertEquals(1, tls.httpRequests.get())
        }
    }

    @Test
    fun public_same_authority_reuses_tls_but_changed_resolver_cannot_reuse_stale_numeric_route() = runBlocking {
        LoopbackHostTls(keepAlive = true).use { tls ->
            val client = tls.client()
            val pinned = PinnedHttpsHostTransport(client, resolveAddresses = { listOf(publicPin()) })
            repeat(2) { assertEquals(200, pinned.executePublicResource(request()).status) }
            assertEquals(1, tls.dials.size); assertEquals(1, tls.connections.get()); assertEquals(2, tls.httpRequests.get())
            val invalid = PinnedHttpsHostTransport(client, resolveAddresses = { listOf(publicPin(), InetAddress.getByName("10.0.0.1")) })
            assertNetworkError(HostNetworkError.DISALLOWED_ORIGIN) { invalid.executePublicResource(request()) }
            assertEquals(1, tls.dials.size); assertEquals(2, tls.httpRequests.get())
            val changed = PinnedHttpsHostTransport(client, resolveAddresses = { listOf(InetAddress.getByName("8.8.4.4")) })
            assertEquals(200, changed.executePublicResource(request()).status)
            assertEquals(listOf("8.8.8.8" to 443, "8.8.4.4" to 443), tls.dials.toList())
            assertEquals(2, tls.connections.get()); assertEquals(3, tls.httpRequests.get())
        }
    }

    @Test
    fun ordinary_and_media_keep_default_user_agent_when_not_captured() = runBlocking {
        for (media in listOf(false, true)) LoopbackHostTls().use { tls ->
            val pinned = transport(tls)
            val response = if (media) pinned.executePublicResource(request()) else pinned.execute(request())
            assertEquals(200, response.status)
            val userAgents = tls.recordedRequest().lineSequence().filter { it.startsWith("User-Agent:", ignoreCase = true) }.toList()
            assertEquals(1, userAgents.size)
            assertTrue(userAgents.single().substringAfter(": ").startsWith("okhttp/"))
            assertEquals(1, tls.httpRequests.get())
        }
    }

    @Test
    fun ordinary_preserves_supplied_user_agent_without_adding_default() = runBlocking {
        LoopbackHostTls().use { tls ->
            val response = transport(tls).execute(request(headers = mapOf("uSeR-aGeNt" to "exact-captured-UA/1.0 (source-session)")))
            assertEquals(200, response.status)
            val userAgents = tls.recordedRequest().lineSequence().filter { it.startsWith("User-Agent:", ignoreCase = true) }.toList()
            assertEquals(listOf("uSeR-aGeNt: exact-captured-UA/1.0 (source-session)"), userAgents)
            assertEquals(1, tls.httpRequests.get())
        }
    }

    private suspend fun assertNetworkError(error: HostNetworkError, block: suspend () -> Unit) {
        try { block(); fail("Expected $error") } catch (failure: HostNetworkException) { assertEquals(error, failure.error) }
    }

    private fun publicPin() = InetAddress.getByAddress("localhost", byteArrayOf(8, 8, 8, 8))
    private fun transport(tls: LoopbackHostTls) = PinnedHttpsHostTransport(tls.client(), resolveAddresses = { listOf(publicPin()) })
    private fun request(url: String = "https://localhost/image.png", headers: Map<String, String> = mapOf("Accept" to "image/png")) =
        HostHttpRequest(URI(url), NetworkMethod.GET, headers, DecodeMode.AUTO, null, null, 5_000, 1_024)
}

/** Real JSSE loopback TLS. Only the numeric TCP destination is routed; TLS and HTTP use the real client. */
internal class LoopbackHostTls(
    private val response: String = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok",
    private val holdResponse: Boolean = false,
    private val holdFirstResponse: Boolean = false,
    private val keepAlive: Boolean = false,
    private val onFirstHttpByte: () -> Unit = {},
    private val tunnelProxy: Boolean = false,
    private val proxyResponse: String? = null,
    private val responseHeadersDelayMs: Long = 0,
    private val responseBodyDelayMs: Long = 0,
    private val closeOnReuse: Boolean = false,
    private val http2: Boolean = false,
) : AutoCloseable {
    val socketCreations = AtomicInteger()
    val connections = AtomicInteger()
    val httpRequests = AtomicInteger()
    val partialWriteBytes = AtomicInteger()
    val dials = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
    val wire = ByteArrayOutputStream()
    val proxyRequests = AtomicInteger()
    private val connectWire = ByteArrayOutputStream()
    val requestReceived = CompletableDeferred<Unit>()
    val closed = CountDownLatch(1)
    private val responseHeadersReceived = CountDownLatch(1)
    val tlsReady = AtomicBoolean()
    var onTls: () -> Unit = {}
    var onResponseHeaders: () -> Unit = {}
    var onSocketStage: (String) -> Unit = {}
    var afterSocketRead: () -> Unit = {}
    var failPartialWrite = false
    private val stopping = AtomicBoolean()
    private val workerFailure = java.util.concurrent.atomic.AtomicReference<Throwable>()
    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
    private val connectionWorkers = Collections.synchronizedList(mutableListOf<Thread>())
    private val password = "changeit".toCharArray()
    private val keyStore = KeyStore.getInstance("PKCS12").apply {
        load(Base64.getMimeDecoder().decode(KEYSTORE).inputStream(), password)
    }
    private val trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null); setCertificateEntry("loopback", keyStore.getCertificate("loopback"))
        })
    }.trustManagers.filterIsInstance<X509TrustManager>().single()
    private val serverContext = SSLContext.getInstance("TLS").apply {
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, password) }
        init(managers.keyManagers, null, null)
    }
    private val clientContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
    private val server = (serverContext.serverSocketFactory.createServerSocket(0, 50, InetAddress.getLoopbackAddress()) as SSLServerSocket).apply {
        if (http2) sslParameters = sslParameters.apply { applicationProtocols = arrayOf("h2") }
    }
    private val proxyServer = if (tunnelProxy) ServerSocket(0, 50, InetAddress.getLoopbackAddress()) else null
    private val worker = thread(isDaemon = true, name = "HostTransportLoopbackTls") {
        while (!stopping.get()) {
            val socket = try { server.accept() as SSLSocket } catch (_: IOException) { break }
            sockets += socket
            connections.incrementAndGet()
            val connectionWorker = thread(start = false, isDaemon = true, name = "HostTransportTlsConnection") {
                serve(socket)
            }
            connectionWorkers += connectionWorker
            connectionWorker.start()
        }
    }
    private val proxyWorker = proxyServer?.let { listener ->
        thread(isDaemon = true, name = "HostTransportConnectProxy") {
            while (!stopping.get()) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                sockets += socket
                val relay = thread(start = false, isDaemon = true, name = "HostTransportProxyConnection") { serveProxy(socket) }
                connectionWorkers += relay
                relay.start()
            }
        }
    }

    private fun serveProxy(socket: Socket) {
        try {
            socket.use { connection ->
                connection.soTimeout = 5_000
                val input = connection.inputStream
                val header = ByteArrayOutputStream()
                while (!header.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
                    val value = input.read()
                    if (value == -1) return
                    header.write(value)
                }
                synchronized(connectWire) { header.writeTo(connectWire) }
                proxyRequests.incrementAndGet()
                connection.outputStream.write((proxyResponse ?: "HTTP/1.1 200 Connection Established\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                connection.outputStream.flush()
                if (proxyResponse != null) return
                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { upstream ->
                    sockets += upstream
                    val upload = thread(isDaemon = true, name = "HostTransportProxyUpload") {
                        try { input.copyTo(upstream.outputStream) } catch (_: IOException) { }
                        finally { runCatching { upstream.close() } }
                    }
                    try { upstream.inputStream.copyTo(connection.outputStream) }
                    finally { connection.close(); upstream.close(); upload.join(5_000) }
                }
            }
        } catch (_: IOException) {
            // TLS rejection and owner cancellation close either side of the CONNECT tunnel.
        } catch (failure: Throwable) {
            workerFailure.compareAndSet(null, failure)
        }
    }

    private fun serve(socket: SSLSocket) {
        try {
            socket.use { connection ->
                connection.soTimeout = 5_000
                connection.startHandshake()
                if (http2) {
                    assertEquals("h2", connection.applicationProtocol)
                    serveHttp2(connection)
                    return
                }
                val input = connection.inputStream
                var responded = false
                do {
                    val first = input.read()
                    if (first == -1) return
                    // Close only after reuse has started, before processing its request or sending a response.
                    if (closeOnReuse && responded) return
                    onFirstHttpByte()
                    synchronized(wire) { wire.write(first) }
                    val header = ByteArrayOutputStream().apply { write(first) }
                    while (!header.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
                        val value = input.read()
                        if (value == -1) return
                        header.write(value)
                        synchronized(wire) { wire.write(value) }
                    }
                    val length = header.toString("ISO-8859-1").lineSequence()
                        .firstOrNull { line -> line.startsWith("Content-Length:", true) }
                        ?.substringAfter(':')?.trim()?.toInt() ?: 0
                    repeat(length) {
                        val value = input.read()
                        if (value == -1) return
                        synchronized(wire) { wire.write(value) }
                    }
                    httpRequests.incrementAndGet()
                    requestReceived.complete(Unit)
                    if (holdResponse) {
                        while (input.read() != -1) Unit
                        return
                    }
                    val raw = if (keepAlive) response.replace("Connection: close\r\n", "") else response
                    if (responseHeadersDelayMs > 0 && closed.await(responseHeadersDelayMs, TimeUnit.MILLISECONDS)) return
                    val output = connection.outputStream
                    if (responseBodyDelayMs > 0) {
                        val bodyStart = raw.indexOf("\r\n\r\n") + 4
                        output.write(raw.substring(0, bodyStart).toByteArray(Charsets.ISO_8859_1))
                        output.flush()
                        assertTrue("Client did not receive response headers", responseHeadersReceived.await(5, TimeUnit.SECONDS))
                        if (closed.await(responseBodyDelayMs, TimeUnit.MILLISECONDS)) return
                        output.write(raw.substring(bodyStart).toByteArray(Charsets.ISO_8859_1))
                    } else {
                        output.write(raw.toByteArray(Charsets.ISO_8859_1))
                    }
                    output.flush()
                    responded = true
                } while (keepAlive && !stopping.get())
            }
        } catch (_: IOException) {
            // Handshake rejection, cancellation and incomplete exchanges are scripted by tests.
        } catch (failure: Throwable) {
            workerFailure.compareAndSet(null, failure)
        }
    }

    /** Minimal RFC 9113 peer for sequential bounded requests; HPACK status 200 is static index 8. */
    private fun serveHttp2(connection: SSLSocket) {
        val input = java.io.DataInputStream(connection.inputStream)
        val output = java.io.DataOutputStream(connection.outputStream)
        val preface = ByteArray(24).also(input::readFully)
        assertEquals("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", preface.toString(Charsets.US_ASCII))
        fun frame(type: Int, flags: Int, stream: Int, payload: ByteArray = byteArrayOf()) {
            output.writeByte(payload.size ushr 16)
            output.writeByte(payload.size ushr 8)
            output.writeByte(payload.size)
            output.writeByte(type)
            output.writeByte(flags)
            output.writeInt(stream)
            output.write(payload)
            output.flush()
        }
        frame(4, 0, 0) // SETTINGS
        val headersSeen = mutableSetOf<Int>()
        while (!stopping.get()) {
            val first = input.read()
            if (first < 0) return
            val length = (first shl 16) or (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
            val type = input.readUnsignedByte()
            val flags = input.readUnsignedByte()
            val stream = input.readInt() and 0x7fffffff
            check(length <= 16384)
            val payload = ByteArray(length).also(input::readFully)
            when (type) {
                4 -> if (flags and 1 == 0) frame(4, 1, 0)
                6 -> if (flags and 1 == 0) frame(6, 1, 0, payload)
                7 -> return
                1 -> {
                    onFirstHttpByte()
                    check(headersSeen.add(stream))
                }
            }
            if ((type == 0 || type == 1) && flags and 1 != 0) {
                check(headersSeen.remove(stream))
                if (closeOnReuse && httpRequests.get() > 0) return
                val requestNumber = httpRequests.incrementAndGet()
                requestReceived.complete(Unit)
                if (holdResponse || holdFirstResponse && requestNumber == 1) continue
                frame(1, 4, stream, byteArrayOf(0x88.toByte())) // HEADERS, END_HEADERS
                frame(0, 1, stream, "ok".toByteArray(Charsets.US_ASCII)) // DATA, END_STREAM
            }
        }
    }

    fun client(trusted: Boolean = true): OkHttpClient {
        val builder = OkHttpClient.Builder().socketFactory(object : SocketFactory() {
            override fun createSocket(): Socket {
                socketCreations.incrementAndGet()
                return object : Socket() {
                    override fun connect(endpoint: SocketAddress, timeout: Int) {
                        val address = endpoint as InetSocketAddress
                        dials += address.address.hostAddress to address.port
                        onSocketStage("connect")
                        super.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), proxyServer?.localPort ?: server.localPort), timeout)
                    }
                    override fun getOutputStream(): OutputStream {
                        val delegate = super.getOutputStream()
                        val socket = this
                        return object : OutputStream() {
                            override fun write(value: Int) { onSocketStage(if (tlsReady.get()) "send" else "tls"); delegate.write(value) }
                            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                onSocketStage(if (tlsReady.get()) "send" else "tls")
                                if (tlsReady.get() && failPartialWrite) {
                                    val partial = minOf(length, 12)
                                    delegate.write(bytes, offset, partial)
                                    partialWriteBytes.addAndGet(partial)
                                    // The scripted write failure breaks TCP too; do not leave JSSE
                                    // draining a live peer that is waiting for the rest of this record.
                                    socket.close()
                                    throw IOException("Interrupted TLS record write")
                                }
                                delegate.write(bytes, offset, length)
                            }
                            override fun flush() = delegate.flush()
                        }
                    }
                    override fun getInputStream(): InputStream {
                        val delegate = super.getInputStream()
                        return object : InputStream() {
                            override fun read(): Int {
                                if (tlsReady.get()) onSocketStage("read")
                                return delegate.read().also { if (it >= 0) afterSocketRead() }
                            }
                            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                                if (tlsReady.get()) onSocketStage("read")
                                return delegate.read(bytes, offset, length).also { if (it > 0) afterSocketRead() }
                            }
                        }
                    }
                    override fun close() { closed.countDown(); super.close() }
                }.also { sockets += it }
            }
            override fun createSocket(host: String, port: Int): Socket = throw AssertionError("Unpinned socket")
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw AssertionError("Unpinned socket")
            override fun createSocket(host: InetAddress, port: Int): Socket = throw AssertionError("Unpinned socket")
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw AssertionError("Unpinned socket")
        }).eventListener(object : EventListener() {
            override fun secureConnectEnd(call: Call, handshake: Handshake?) { tlsReady.set(true); onTls() }
            override fun responseHeadersEnd(call: Call, response: Response) { responseHeadersReceived.countDown(); onResponseHeaders() }
        })
        if (trusted) builder.sslSocketFactory(clientContext.socketFactory, trustManager)
        return builder.build()
    }

    fun recordedRequest(): String = synchronized(wire) { wire.toString("ISO-8859-1") }
    fun recordedConnect(): String = synchronized(connectWire) { connectWire.toString("ISO-8859-1") }
    fun assertNoHttp() {
        if (closed.count == 0L) synchronized(connectionWorkers) { connectionWorkers.forEach { it.join(5_000) } }
        assertEquals("Unexpected HTTP bytes", "", recordedRequest())
    }
    fun assertClosed() {
        assertTrue("Client socket stayed open", closed.await(5, TimeUnit.SECONDS))
        synchronized(connectionWorkers) { connectionWorkers.forEach { it.join(5_000) } }
    }
    override fun close() {
        stopping.set(true)
        responseHeadersReceived.countDown()
        server.close()
        proxyServer?.close()
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
        worker.join(5_000)
        proxyWorker?.join(5_000)
        synchronized(connectionWorkers) { connectionWorkers.forEach { it.join(5_000) } }
        workerFailure.get()?.let { throw AssertionError("Loopback TLS server failed", it) }
    }

    private companion object {
        // Reused localhost-only material from HttpsRepositoryFetcherTest; not a production trust anchor.
        val KEYSTORE = """
MIIEfQIBAzCCBDMGCSqGSIb3DQEHAaCCBCQEggQgMIIEHDCCAqoGCSqGSIb3DQEHBqCCApswggKX
AgEAMIICkAYJKoZIhvcNAQcBMF8GCSqGSIb3DQEFDTBSMDEGCSqGSIb3DQEFDDAkBBDhf3MwmnNC
NO22NMvIhnTYAgIIADAMBggqhkiG9w0CCQUAMB0GCWCGSAFlAwQBKgQQmcuk3CKiSNMrCS6wG9T7
VoCCAiAVcJVgROKrJ+kBGjEGFvYYKaeeVOoS+tFjUVT69IeYPZRdpt2j0H02QGk3EV0/0C9GWhFW
WzvaRz5QZlRB32KpmubxteXf9gle/hyUT0NMhzKx25ChHTHVxCXkWDg5ZIOFOlcj+MPwmyuWk6qa
vik6OgPOsrstiKq+ajkBNGkVUKrFz8KDeRtWpT5JvR6JkkORKskvpipGWhqJi/Wr+9LnYj3HLfJy
/QNOJjy6PxRcLaE5DVxNeVni8Jv474D+D37VjwfJI8GJgpKqmAdd7udmttr2+k2Mm8fJeVLiWCpL
Poc6Eng8PzGd9krEftGOZ9wL3OfknwC36M5N8cQGBSkbrf0aGjPijnzDS3CglUQtUTcPKxnUUjC/
08W0Lv7NzS2LR7lOrA5aWZ77vVD4Y69Weudzfa1QiTmBs1eeAz1GY06C8s4IBMjubVfiaEnpPuGu
NbKjm43S8YxTzVGnSDiC1VP5Uz2DpL8hrfPXdLdBKRYXTaG1jmgyKEiJvHtbuIMvYm3i46oeSXmW
8wGdpxcX7n8n73qVOS9w8dTXOrPaVEcUd0cOa5/i/GvSjDQltbUNahSg/ez72cJYKaFEwXQvB+2T
BEJXWAFe6YP7w/I+2VyMnI1x2KBJM9Px+gDXm/EB6oGxPIdcT50L7vzi3rvq4UXU8nmeYyR5NnBX
XPPd7aeRAHFlFVmKYsd/GYKsSC0NCfNuPBnaUWp8IZIWaZgYMIIBagYJKoZIhvcNAQcBoIIBWwSC
AVcwggFTMIIBTwYLKoZIhvcNAQwKAQKggfcwgfQwXwYJKoZIhvcNAQUNMFIwMQYJKoZIhvcNAQUM
MCQEEMw+qr1zfdf+Skz5RFcp+PQCAggAMAwGCCqGSIb3DQIJBQAwHQYJYIZIAWUDBAEqBBCa1MDJ
3APeEVKwIWTQmXdrBIGQPVyv73LrvhD/BvBLS/o9jKBdJojtl0OJRnMIvoBv0g+A8J+oisrqjo/F
Ec/GnWXFCTwtbe4nTYo4ohIokPTMgS/bDa3crQX2FENwOmFvplx4UWS7ErvFpjl7CnvkR8L/KBiC
Mk5DT4+aS5wbxC2zhHLYNRFBveXc8dVow/fMdZaP6STO95e7+E5ya5Y2YfAtMUYwHwYJKoZIhvcN
AQkUMRIeEABsAG8AbwBwAGIAYQBjAGswIwYJKoZIhvcNAQkVMRYEFNZJUfYf1kNuQHXV8qBjMMgY
4CtUMEEwMTANBglghkgBZQMEAgEFAAQgtRrQmGOfiAZE96LVEp/h1g9vZGg797Q0YtYl8u6lHCkE
CBVGFHYemujoAgIIAA==
""".trimIndent()
    }
}
