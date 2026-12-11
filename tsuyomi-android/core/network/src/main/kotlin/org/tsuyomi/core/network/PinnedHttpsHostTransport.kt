/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.tsuyomi.shared.sourcecontract.NetworkMethod

/** Internal cancellation of transport-owned work, translated to TIMEOUT outside that child. */
internal class HostRequestDeadlineExceeded : CancellationException("Pinned HTTPS request deadline exceeded")

/** Conservative public-unicast policy shared by DNS answers and the pinned transport. */
object PublicInternetAddressPolicy {
    private val nonPublicIpv4 = listOf(
        cidr4("0.0.0.0", 8),
        cidr4("10.0.0.0", 8),
        cidr4("100.64.0.0", 10),
        cidr4("127.0.0.0", 8),
        cidr4("169.254.0.0", 16),
        cidr4("172.16.0.0", 12),
        cidr4("192.0.0.0", 24),
        cidr4("192.0.2.0", 24),
        cidr4("192.88.99.0", 24),
        cidr4("192.168.0.0", 16),
        cidr4("198.18.0.0", 15),
        cidr4("198.51.100.0", 24),
        cidr4("203.0.113.0", 24),
        cidr4("224.0.0.0", 4),
        cidr4("240.0.0.0", 4),
    )
    private val nonPublicIpv6 = listOf(
        cidr6("2001::", 23),
        cidr6("2001:db8::", 32),
        cidr6("2002::", 16),
        cidr6("3ffe::", 16),
        cidr6("3fff::", 20),
    )

    fun isPublicGlobalUnicast(address: InetAddress): Boolean {
        val bytes = address.address
        return when {
            address is Inet4Address && bytes.size == 4 -> nonPublicIpv4.none { (base, prefix) -> contains(bytes, base, prefix) }
            address is Inet6Address && bytes.size == 16 && address.scopeId == 0 -> {
                if (isIpv4Mapped(bytes)) return false
                // Only 2000::/3 global unicast is admitted; this excludes local, multicast,
                // unspecified, IPv4-compatible and NAT64 well-known ranges.
                (bytes[0].toInt() and 0xe0) == 0x20 && nonPublicIpv6.none { (base, prefix) -> contains(bytes, base, prefix) }
            }
            else -> false
        }
    }

    private fun isIpv4Mapped(bytes: ByteArray): Boolean =
        bytes.take(10).all { it == 0.toByte() } && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()

    private fun cidr4(value: String, prefix: Int): Pair<ByteArray, Int> =
        InetAddress.getByName(value).address to prefix

    private fun cidr6(value: String, prefix: Int): Pair<ByteArray, Int> =
        InetAddress.getByName(value).address to prefix

    private fun contains(address: ByteArray, base: ByteArray, prefix: Int): Boolean {
        val wholeBytes = prefix / 8
        val remainingBits = prefix % 8
        for (index in 0 until wholeBytes) if (address[index] != base[index]) return false
        if (remainingBits == 0) return true
        val mask = 0xff shl (8 - remainingBits)
        return (address[wholeBytes].toInt() and mask) == (base[wholeBytes].toInt() and mask)
    }
}

/** Admits logical origins and direct DNS; OkHttp owns configured routing, TLS, pooling and HTTP framing. */
class PinnedHttpsHostTransport internal constructor(
    private val client: OkHttpClient,
    private val resolveAddresses: (String) -> List<InetAddress> = { client.dns.lookup(it) },
    private val nanoTime: () -> Long = System::nanoTime,
) : HostNativeSingleHandoffTransport, HostPublicResourceTransport {
    constructor() : this(DEFAULT_CLIENT)


    /** Honor the configured first choice without exposing alternate proxy/direct fallback routes. */
    private val singleRouteProxySelector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = client.proxySelector.select(uri).orEmpty().take(1)
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {
            client.proxySelector.connectFailed(uri, sa, ioe)
        }
    }

    /** Credential-free GET only, using the same configured routing and origin admission as source reads. */
    override suspend fun executePublicResource(request: HostHttpRequest): HostHttpResponse =
        executeBounded(request, null, native = false, resource = true)

    internal suspend fun execute(request: HostHttpRequest): HostHttpResponse =
        executeBounded(request, null, native = false, resource = false)

    suspend fun executeSingleHandoff(request: HostHttpRequest, vettedAddresses: List<InetAddress>): HostHttpResponse =
        executeBounded(request, vettedAddresses, native = true, resource = false)

    override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse =
        executeBounded(request, null, native = true, resource = false)

    private suspend fun executeBounded(request: HostHttpRequest, suppliedPins: List<InetAddress>?, native: Boolean,
        resource: Boolean): HostHttpResponse {
        val trace = SourceReadTrace.current()
        try {
            return withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                trace?.begin(SourceReadTrace.Stage.NATIVE_VALIDATION)
                val target = validateRequest(request, native, resource)
                trace?.target(target.host)
                trace?.pass(SourceReadTrace.Stage.NATIVE_VALIDATION)
                val timeout = minOf(request.timeoutMs, MAX_TOTAL_TIMEOUT_MS)
                val started = nanoTime()
                kotlinx.coroutines.coroutineScope {
                    val deadlineJob = currentCoroutineContext().job
                    val watchdog = launch {
                        kotlinx.coroutines.delay(timeout.toLong())
                        trace?.cancellation(SourceReadTrace.Reason.WATCHDOG)
                        deadlineJob.cancel(HostRequestDeadlineExceeded())
                    }
                    try {
                        val pins = suppliedPins?.let { admitAddresses(target.host, target.isIpLiteral, it, trace) }
                        ensureRequestCurrent(started, timeout)
                        exchange(request, target, pins, native, resource || request.media, started, timeout, trace)
                    } finally { watchdog.cancel() }
                }
            }
        } catch (_: HostRequestDeadlineExceeded) {
            currentCoroutineContext().ensureActive()
            trace?.failure(SourceReadTrace.Reason.TIMEOUT)
            throw HostNetworkException(HostNetworkError.TIMEOUT)
        } catch (failure: Throwable) {
            trace?.failure(failure)
            throw failure
        }
    }

    private fun admitAddresses(host: String, literal: Boolean, answers: List<InetAddress>,
        trace: SourceReadTrace.Handle?): Pins {
        trace?.begin(SourceReadTrace.Stage.ADDRESS_ADMISSION)
        if (answers.isEmpty()) throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
        var synthetic = false
        for (address in answers) {
            if (PublicInternetAddressPolicy.isPublicGlobalUnicast(address)) continue
            if (!isSyntheticDnsAddress(address) || !synthetic && !isSyntheticDnsHostname(host, literal)) {
                throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
            }
            synthetic = true
        }
        val addresses = answers.map { InetAddress.getByAddress(it.address) }.distinct()
        trace?.pass(SourceReadTrace.Stage.ADDRESS_ADMISSION, count = addresses.size)
        return Pins(addresses, synthetic)
    }

    private suspend fun exchange(request: HostHttpRequest, target: Target, pins: Pins?, native: Boolean,
        media: Boolean, started: Long, timeout: Int, trace: SourceReadTrace.Handle?): HostHttpResponse {
        val context = currentCoroutineContext()
        var exchanges = 0
        var originalHeaders: Headers? = null
        var connects = 0
        val activeConnection = AtomicReference<Connection?>()
        val timedOut = AtomicBoolean()
        fun closeActiveConnection() {
            timedOut.set(true)
            val connection = activeConnection.getAndSet(null)
            if (!media || connection?.protocol() != Protocol.HTTP_2) {
                runCatching { connection?.socket()?.close() }
            }
        }
        val dns = PinnedDns(target.host, target.isIpLiteral, pins?.addresses)
        val baseClient = if (media && client === DEFAULT_CLIENT) MEDIA_CLIENT else client
        val builder = baseClient.newBuilder()
            .dns(dns)
            .proxySelector(singleRouteProxySelector)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .fastFallback(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .connectTimeout(minOf(timeout, CONNECT_TIMEOUT_MS).toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(remainingMillis(started, timeout).coerceAtLeast(1).toLong(), TimeUnit.MILLISECONDS)
        builder.interceptors().clear()
        builder.networkInterceptors().clear()
        builder.addNetworkInterceptor { chain ->
            try {
                if (++exchanges != 1) throw HostNetworkException(HostNetworkError.TRANSPORT)
                val connection = chain.connection() ?: throw HostNetworkException(HostNetworkError.TRANSPORT)
                activeConnection.set(connection)
                if (timedOut.get()) closeActiveConnection()
                val route = connection.route()
                trace?.connection(if (connection.protocol() == Protocol.HTTP_2) SourceReadTrace.Protocol.HTTP_2
                    else SourceReadTrace.Protocol.HTTP_1_1, reused = connects == 0)
                if (connection.handshake() == null || route.address.url.host != target.host || route.address.url.port != target.port) {
                    throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
                }
                if (route.proxy.type() == Proxy.Type.DIRECT && pins?.addresses?.first()?.let { it != route.socketAddress.address } == true) {
                    throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
                }
                // Reused connections still require current route, TLS and per-request acceptance.
                // Runs before CallServer writes this request's source HTTP bytes.
                runBlocking(context) {
                    ensureRequestCurrent(started, timeout)
                    if (native) {
                        trace?.begin(SourceReadTrace.Stage.NATIVE_ACCEPTANCE)
                        requireNotNull(request.nativeAcceptance).invoke()
                        ensureRequestCurrent(started, timeout)
                        trace?.pass(SourceReadTrace.Stage.NATIVE_ACCEPTANCE)
                    }
                }
                val outgoing = chain.request().newBuilder()
                // Native credentials stay exact; ordinary/public requests keep the client's default user agent.
                if (native && request.headers.keys.none { it.equals("User-Agent", true) }) outgoing.removeHeader("User-Agent")
                val response = chain.proceed(outgoing.build())
                originalHeaders = response.headers
                // A 503 Retry-After: 0 follow-up ignores retryOnConnectionFailure. Hide only its
                // internal trigger; the host receives the original complete ordered fields.
                if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
            } catch (failure: Throwable) { throw ExchangeFailure(failure) }
        }
        val wire = Request.Builder().url(target.url).headers(target.headers)
        request.referrer?.let { wire.header("Referer", it.toASCIIString()) }
        if (target.accept != null && request.headers.keys.none { it.equals("Accept", true) }) wire.header("Accept", target.accept)
        val body = if (request.method == NetworkMethod.POST) object : RequestBody() {
            override fun contentType(): okhttp3.MediaType? = null
            override fun contentLength(): Long = request.body?.size?.toLong() ?: 0L
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) { request.body?.let { sink.write(it) } }
        } else null
        wire.method(request.method.name, body)
        val call = builder.build().newCall(wire.build())
        call.addEventListener(object : EventListener() {
            override fun proxySelectEnd(call: Call, url: okhttp3.HttpUrl, proxies: List<Proxy>) {
                val proxy = proxies.firstOrNull()
                dns.proxyHost = if (proxy?.type() == Proxy.Type.HTTP) {
                    (proxy.address() as? InetSocketAddress)?.hostString?.lowercase(Locale.ROOT)
                } else null
            }
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                try {
                    if (++connects != 1) throw HostNetworkException(HostNetworkError.TRANSPORT)
                    if (proxy.type() == Proxy.Type.DIRECT) {
                        val address = inetSocketAddress.address
                        if (!PublicInternetAddressPolicy.isPublicGlobalUnicast(address) &&
                            (!isSyntheticDnsAddress(address) || !isSyntheticDnsHostname(target.host, target.isIpLiteral))) {
                            throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
                        }
                        if (pins?.addresses?.first()?.let { it != inetSocketAddress.address } == true) {
                            throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
                        }
                    }
                } catch (failure: Throwable) { throw ExchangeFailure(failure) }
            }
        })
        if (trace != null) call.addEventListener(traceEvents(trace))
        var completed = false
        return try {
            val result = suspendCancellableCoroutine<HostHttpResponse> { continuation ->
                continuation.invokeOnCancellation {
                    trace?.cancelled(SourceReadTrace.reason(it ?: CancellationException()), owned = true)
                    if (shouldCloseConnection(it)) closeActiveConnection()
                    call.cancel()
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        val cause = if (e is ExchangeFailure) e.failure else e
                        trace?.failure(cause)
                        val failure = transportFailure(cause, native)
                        if (shouldCloseConnection(failure)) closeActiveConnection()
                        continuation.resumeWith(Result.failure(failure))
                    }
                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            context.ensureActive()
                            readResponse(response, originalHeaders ?: response.headers, request, trace)
                        }.recoverCatching { failure ->
                            trace?.failure(failure)
                            throw transportFailure(failure, native)
                        }
                        if (result.isFailure) {
                            if (shouldCloseConnection(result.exceptionOrNull())) closeActiveConnection()
                            call.cancel()
                        }
                        response.close()
                        continuation.resumeWith(result)
                    }
                })
            }
            ensureRequestCurrent(started, timeout)
            trace?.pass(SourceReadTrace.Stage.RESPONSE_COMPLETE)
            completed = true
            result
        } catch (failure: Throwable) {
            if (shouldCloseConnection(failure)) closeActiveConnection()
            throw failure
        } finally {
            if (!completed) call.cancel()
            // Completion releases the response; failed or timed-out sockets are closed so retries dial fresh TLS.
            trace?.cleanup(owned = true, open = null)
        }
    }

    private fun shouldCloseConnection(failure: Throwable?): Boolean =
        failure is HostRequestDeadlineExceeded ||
            failure is TimeoutCancellationException ||
            (failure is HostNetworkException && failure.error in setOf(
                HostNetworkError.TIMEOUT,
                HostNetworkError.TRANSPORT,
                HostNetworkError.OFFLINE,
            ))

    private fun transportFailure(failure: Throwable, native: Boolean): Throwable = when (failure) {
        is InterruptedIOException -> HostNetworkException(HostNetworkError.TIMEOUT)
        is IOException -> HostNetworkException(if (native) HostNetworkError.TRANSPORT else HostNetworkError.OFFLINE)
        else -> failure
    }

    private fun readResponse(response: Response, headers: Headers, request: HostHttpRequest,
        trace: SourceReadTrace.Handle?): HostHttpResponse {
        if (response.code !in 200..599 || headers["Upgrade"] != null ||
            headers.values("Connection").any { value -> value.split(',').any { it.trim().equals("upgrade", true) } }) {
            throw HostNetworkException(HostNetworkError.TRANSPORT)
        }
        val http1 = response.protocol == Protocol.HTTP_1_1
        if (http1 && response.message.length + 16 > MAX_RESPONSE_LINE_BYTES) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
        val budget = HeaderBudget(if (http1) response.message.length + 16 else 0)
        budget.admit(headers)
        val lengths = headers.values("Content-Length")
        val encodings = headers.values("Transfer-Encoding")
        val contentEncodings = headers.values("Content-Encoding")
        // OkHttp owns gzip streaming, CRC and encoded framing; retain raw headers for validation.
        val gzipDecoded = contentEncodings.singleOrNull()?.equals("gzip", true) == true &&
            response.header("Content-Encoding") == null
        if (lengths.size > 1 || lengths.isNotEmpty() && encodings.isNotEmpty() || encodings.size > 1 ||
            (!http1 && (encodings.isNotEmpty() || headers["Connection"] != null || headers["Keep-Alive"] != null ||
                headers["Proxy-Connection"] != null || headers["Upgrade"] != null)) ||
            encodings.any { !it.equals("chunked", true) } ||
            !gzipDecoded && contentEncodings.any { !it.equals("identity", true) }) {
            throw HostNetworkException(HostNetworkError.TRANSPORT)
        }
        val length = lengths.singleOrNull()?.let { value ->
            if (value.isEmpty() || value.any { it !in '0'..'9' }) throw HostNetworkException(HostNetworkError.TRANSPORT)
            value.toLongOrNull() ?: throw HostNetworkException(HostNetworkError.TRANSPORT)
        }
        if (length != null && length > request.maxResponseBytes) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
        trace?.pass(SourceReadTrace.Stage.HEADERS_READ, count = headers.size)
        trace?.begin(SourceReadTrace.Stage.BODY_READ)
        val output = ByteArrayOutputStream(minOf(request.maxResponseBytes, BODY_BUFFER_BYTES))
        val buffer = ByteArray(BODY_BUFFER_BYTES)
        val input = response.body.byteStream()
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, request.maxResponseBytes - output.size() + 1))
            trace?.read(count)
            if (count < 0) break
            if (count > request.maxResponseBytes - output.size()) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
            output.write(buffer, 0, count)
        }
        if (request.method != NetworkMethod.HEAD && response.code != 204 && response.code != 304 &&
            !gzipDecoded && length != null && output.size().toLong() != length) throw HostNetworkException(HostNetworkError.OFFLINE)
        val trailers = response.trailers()
        budget.admit(trailers)
        if (trailers["Content-Length"] != null || trailers["Transfer-Encoding"] != null) throw HostNetworkException(HostNetworkError.TRANSPORT)
        trace?.pass(SourceReadTrace.Stage.BODY_READ)
        val deliveredHeaders = if (gzipDecoded) headers.newBuilder()
            .removeAll("Content-Encoding").removeAll("Content-Length").build() else headers
        return HostHttpResponse(response.code, request.url, HostResponseHeaders.fromEntries(
            List(deliveredHeaders.size) { index -> HostResponseHeaders.Entry(deliveredHeaders.name(index), deliveredHeaders.value(index)) },
        ), output.toByteArray())
    }

    private fun validateRequest(request: HostHttpRequest, native: Boolean, resource: Boolean): Target {
        val uri = request.url
        if (request.timeoutMs <= 0 || request.maxResponseBytes !in 1..MAX_RESPONSE_BODY_BYTES ||
            uri.scheme?.equals("https", ignoreCase = true) != true || uri.isOpaque || uri.rawUserInfo != null || uri.rawFragment != null ||
            resource && (request.method != NetworkMethod.GET || request.body != null || request.referrer != null || uri.port != -1 && uri.port != HTTPS_PORT) ||
            native && (request.nativeAcceptance == null || request.method == NetworkMethod.HEAD) ||
            request.method != NetworkMethod.POST && request.body != null || (request.body?.size ?: 0) > 65536) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        val host = uri.host?.removeSurrounding("[", "]")?.takeIf { it.isNotBlank() && '%' !in it }?.lowercase(Locale.ROOT)
            ?: throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        val port = if (uri.port == -1) HTTPS_PORT else uri.port
        if (port !in 1..65535) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        val literal = isStrictIpv4(host) || ':' in host && isStrictIpv6Literal(host)
        if (':' in host && !literal || !literal && host.all { it in '0'..'9' || it == '.' }) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        if (literal && !PublicInternetAddressPolicy.isPublicGlobalUnicast(InetAddress.getByName(host))) {
            throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
        }
        val authority = (if (':' in host) "[$host]" else host) + if (port == HTTPS_PORT) "" else ":$port"
        if (native && (uri.scheme != "https" || uri.rawAuthority != authority)) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        val path = uri.rawPath.ifEmpty { "/" }
        val target = path + uri.rawQuery?.let { "?$it" }.orEmpty()
        if (target.length > (if (resource) MAX_REQUEST_TARGET_CHARS else 192 * 1024) || target.any { it.code !in 0x21..0x7e }) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        val url = uri.toASCIIString().toHttpUrlOrNull() ?: throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        if (url.host != host || url.port != port || url.encodedPath != path || url.encodedQuery != uri.rawQuery) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        if (native) canonicalProtectedSegments(uri)
        request.referrer?.let { referrer ->
            if (referrer.scheme != "https" || referrer.host == null || referrer.rawUserInfo != null || referrer.rawFragment != null ||
                referrer.toASCIIString().any { it.code !in 0x21..0x7e }) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            if (native) canonicalProtectedSegments(referrer)
        }
        var accept: String? = null
        if (resource) {
            val accepts = request.headers.entries.filter { it.key.equals("Accept", true) }
            if (request.headers.size != accepts.size || accepts.size > 1) throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
            accept = accepts.singleOrNull()?.value ?: "*/*"
            if (accept.isBlank() || accept.length > MAX_ACCEPT_LENGTH || accept.any { it <= '\u001f' || it == '\u007f' }) {
                throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
            }
        }
        val names = request.headers.keys.map { it.lowercase(Locale.ROOT) }
        if (names.size > 32 || names.toSet().size != names.size || names.any { it in NATIVE_FORBIDDEN_HEADERS || it.startsWith("proxy-") || it.startsWith("sec-") } ||
            request.headers.any { (name, value) -> name.isEmpty() || name.any { it.code !in 33..126 || !isTokenCharacter(it) } ||
                value.any { it.code !in 32..126 } }) throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
        val representedHeaders = Headers.Builder().apply {
            request.headers.forEach { (name, value) -> add(name, value) }
        }.build()
        // Never silently trim captured credentials or user agents to fit the client builder.
        request.headers.entries.forEachIndexed { index, (name, value) ->
            if (representedHeaders.name(index) != name || representedHeaders.value(index) != value) {
                throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
            }
        }
        // Bound admitted fields without serializing a second copy of secret headers.
        val headerBytes = target.length.toLong() + authority.length + 128 + request.headers.entries.sumOf { (name, value) ->
            name.length.toLong() + value.length + 4
        } + (request.referrer?.toASCIIString()?.length ?: 0)
        if (headerBytes > 320 * 1024) throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
        return Target(url, host, literal, port, accept, representedHeaders)
    }

    private suspend fun ensureRequestCurrent(started: Long, timeout: Int) {
        currentCoroutineContext().ensureActive()
        if (remainingMillis(started, timeout) <= 0) throw HostNetworkException(HostNetworkError.TIMEOUT)
    }

    private fun remainingMillis(started: Long, timeout: Int): Int {
        val remaining = timeout.toLong() * 1_000_000 - (nanoTime() - started)
        return if (remaining <= 0) 0 else ((remaining + 999_999) / 1_000_000).toInt()
    }

    private fun isSyntheticDnsAddress(address: InetAddress): Boolean = address is Inet4Address &&
        address.address[0] == 198.toByte() && (address.address[1].toInt() and 0xfe) == 18

    private fun isSyntheticDnsHostname(host: String, literal: Boolean): Boolean = !literal && !host.endsWith('.') &&
        runCatching { SNIHostName(host).asciiName == host }.getOrDefault(false)

    private fun isStrictIpv4(host: String): Boolean = host.split('.').let { parts ->
        parts.size == 4 && parts.all { part -> part.isNotEmpty() && (part == "0" || !part.startsWith('0')) &&
            part.all { it in '0'..'9' } && part.toIntOrNull()?.let { it in 0..255 } == true }
    }

    private fun isStrictIpv6Literal(host: String): Boolean = host.contains(':') &&
        host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' } &&
        runCatching { InetAddress.getByName(host) is Inet6Address }.getOrDefault(false)

    private fun isTokenCharacter(char: Char): Boolean = char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "!#$%&'*+-.^_`|~"

    private data class Target(val url: okhttp3.HttpUrl, val host: String, val isIpLiteral: Boolean, val port: Int,
        val accept: String?, val headers: Headers)
    private data class Pins(val addresses: List<InetAddress>, val synthetic: Boolean)

    /** Pooling keys retain no request context or credentials; next-hop DNS belongs to OkHttp routing. */
    private inner class PinnedDns(val host: String, val literal: Boolean, val pins: List<InetAddress>?) : Dns {
        private val resolver = resolveAddresses
        var proxyHost: String? = null

        override fun lookup(hostname: String): List<InetAddress> = try {
            val origin = hostname == host && hostname != proxyHost
            if (origin && pins != null) listOf(pins.first()) else {
                val answers = try { resolver(hostname) } catch (_: Throwable) { throw HostNetworkException(HostNetworkError.OFFLINE) }
                if (origin) admitAddresses(host, literal, answers, null).addresses.take(1) else answers.take(1)
            }
        } catch (failure: Throwable) { throw ExchangeFailure(failure) }

        override fun equals(other: Any?): Boolean = other is PinnedDns &&
            host == other.host && literal == other.literal && pins == other.pins && resolver == other.resolver
        override fun hashCode(): Int = 31 * (31 * (31 * host.hashCode() + literal.hashCode()) + pins.hashCode()) + resolver.hashCode()
    }

    private class ExchangeFailure(val failure: Throwable) : IOException(null, failure)

    private class HeaderBudget(var bytes: Int, var count: Int = 0) {
        fun admit(headers: Headers) {
            for (index in 0 until headers.size) {
                val name = headers.name(index)
                val value = headers.value(index)
                if (name.isEmpty() || name.any { it.code !in 33..126 || !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~") } ||
                    value.any { it == '\u007f' || it < ' ' && it != '\t' || it.code > 255 }) throw HostNetworkException(HostNetworkError.TRANSPORT)
                val lineBytes = name.length + value.length + 4
                bytes += lineBytes
                if (++count > MAX_RESPONSE_HEADERS || lineBytes > MAX_RESPONSE_LINE_BYTES || bytes > MAX_RESPONSE_HEADER_BYTES) {
                    throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
                }
            }
            bytes += 2
            if (bytes > MAX_RESPONSE_HEADER_BYTES) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
        }
    }

    private fun traceEvents(trace: SourceReadTrace.Handle): EventListener = object : EventListener() {
        override fun dnsStart(call: Call, domainName: String) {
            trace.begin(SourceReadTrace.Stage.DNS)
        }
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            trace.pass(SourceReadTrace.Stage.DNS, count = inetAddressList.size)
        }
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            trace.begin(SourceReadTrace.Stage.TCP_CONNECT)
        }
        override fun secureConnectStart(call: Call) {
            trace.pass(SourceReadTrace.Stage.TCP_CONNECT)
            trace.begin(SourceReadTrace.Stage.TLS_HANDSHAKE)
        }
        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            trace.pass(SourceReadTrace.Stage.TLS_HANDSHAKE)
            trace.pass(SourceReadTrace.Stage.HOSTNAME_VERIFICATION)
        }
        override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
            trace.failure(ioe)
        }
        override fun requestHeadersStart(call: Call) {
            trace.begin(SourceReadTrace.Stage.REQUEST_WRITE)
        }
        override fun requestHeadersEnd(call: Call, request: Request) {
            trace.pass(SourceReadTrace.Stage.REQUEST_WRITE)
        }
        override fun responseHeadersStart(call: Call) {
            trace.begin(SourceReadTrace.Stage.STATUS_READ)
        }
        override fun responseHeadersEnd(call: Call, response: Response) {
            trace.status(response.code)
            trace.pass(SourceReadTrace.Stage.STATUS_READ)
            trace.begin(SourceReadTrace.Stage.HEADERS_READ)
        }
        override fun callFailed(call: Call, ioe: IOException) {
            trace.failure(if (ioe is ExchangeFailure) ioe.failure else ioe)
        }
    }

    private companion object {
        val DEFAULT_CLIENT by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(5, 30, TimeUnit.SECONDS))
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }
        val MEDIA_CLIENT by lazy {
            OkHttpClient.Builder()
                .dispatcher(Dispatcher().apply { maxRequestsPerHost = 8 })
                .connectionPool(ConnectionPool(8, 30, TimeUnit.SECONDS))
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }
        const val HTTPS_PORT = 443
        const val CONNECT_TIMEOUT_MS = 15_000
        const val MAX_TOTAL_TIMEOUT_MS = 120_000
        const val MAX_RESPONSE_HEADER_BYTES = 16 * 1024
        const val MAX_RESPONSE_LINE_BYTES = 8 * 1024
        const val MAX_RESPONSE_HEADERS = 128
        const val MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024
        const val BODY_BUFFER_BYTES = 4 * 1024
        const val MAX_ACCEPT_LENGTH = 512
        const val MAX_REQUEST_TARGET_CHARS = 4_096
        val NATIVE_FORBIDDEN_HEADERS = setOf("host", "content-length", "connection", "accept-encoding", "referer", "transfer-encoding", "te", "trailer", "upgrade", "expect")
    }
}
