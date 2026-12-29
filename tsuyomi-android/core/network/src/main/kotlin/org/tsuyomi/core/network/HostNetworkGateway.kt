/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.net.URI
import java.net.HttpCookie
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.NetworkCacheState
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceCookieMode
import org.tsuyomi.shared.sourcecontract.SourceNetworkRequest
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse

/** Immutable grant derived from the active signed manifest and the user's accepted review. */
data class SourceNetworkGrant(
    val sourceId: String,
    val extensionVersion: String,
    val origins: Set<HttpsOrigin>,
    val cookieMode: SourceCookieMode,
    val cookieOrigins: Set<HttpsOrigin>,
    val legacyHttpRedirectOrigins: Set<HttpsOrigin> = emptySet(),
    val maxConcurrentRequests: Int,
    val requestTimeoutMs: Int,
    val maxResponseBytes: Int,
    val remoteReadPolicy: RemoteOperationRequestPolicy? = null,
    val remoteTargetsPolicy: RemoteOperationRequestPolicy? = null,
    val remoteAddPolicy: RemoteOperationRequestPolicy? = null,
    val remoteRemovePolicy: RemoteOperationRequestPolicy? = null,
    val remoteMovePolicy: RemoteOperationRequestPolicy? = null,
    val updateCheckPolicy: RemoteOperationRequestPolicy? = null,
    val protectedReadRules: List<ProtectedSourceReadRule> = emptyList(),
    val protectedSurfaces: List<ProtectedSourceSurface> = emptyList(),
    val protectedReadRootReferrers: Set<String> = emptySet(),
    val protectedNativeRules: List<ProtectedSourceNativeRule> = emptyList(),
    val protectedMutationRules: List<ProtectedSourceMutationRule> = emptyList(),
) {
    init {
        require(sourceId.isNotBlank() && extensionVersion.isNotBlank())
        require(protectedReadRootReferrers.all { value ->
            val uri = URI(value)
            uri.scheme == "https" && uri.userInfo == null && uri.rawPath == "/" && uri.rawQuery == null && uri.rawFragment == null &&
                origins.any { it.canonical + "/" == value }
        })
        require(origins.isNotEmpty())
        require(maxConcurrentRequests in 1..8)
        require(requestTimeoutMs in 1_000..120_000)
        require(maxResponseBytes in 1_024..16_777_216)
        require(cookieMode != SourceCookieMode.NONE || cookieOrigins.isEmpty())
        require(cookieOrigins.all { cookieOrigin -> origins.any { it.canonical == cookieOrigin.canonical } })
        require(legacyHttpRedirectOrigins.all { redirectOrigin ->
            origins.any { it.canonical == redirectOrigin.canonical } &&
                URI(redirectOrigin.canonical).port in setOf(-1, 443)
        })
        require(remoteReadPolicy == null || remoteReadPolicy.remoteBookIdParameter == null)
        require(remoteReadPolicy == null || remoteReadPolicy.targetIdParameter == null)
        require(remoteReadPolicy == null || origins.any { it.canonical == remoteReadPolicy.origin.canonical })
        require(remoteTargetsPolicy == null || remoteTargetsPolicy.remoteBookIdParameter == null)
        require(remoteTargetsPolicy == null || remoteTargetsPolicy.targetIdParameter == null)
        require(remoteTargetsPolicy == null || remoteTargetsPolicy.cursorParameter == null)
        require(remoteTargetsPolicy == null || origins.any { it.canonical == remoteTargetsPolicy.origin.canonical })
        require(remoteAddPolicy == null || remoteAddPolicy.remoteBookIdParameter != null)
        require(remoteAddPolicy == null || remoteAddPolicy.cursorParameter == null)
        require(remoteAddPolicy == null || origins.any { it.canonical == remoteAddPolicy.origin.canonical })
        require(remoteRemovePolicy == null || remoteRemovePolicy.remoteBookIdParameter != null)
        require(remoteRemovePolicy == null || remoteRemovePolicy.cursorParameter == null)
        require(remoteRemovePolicy == null || origins.any { it.canonical == remoteRemovePolicy.origin.canonical })
        require(remoteMovePolicy == null || remoteMovePolicy.remoteBookIdParameter != null)
        require(remoteMovePolicy == null || remoteMovePolicy.targetIdParameter != null)
        require(remoteMovePolicy == null || remoteMovePolicy.cursorParameter == null)
        require(remoteMovePolicy == null || origins.any { it.canonical == remoteMovePolicy.origin.canonical })
        require(updateCheckPolicy == null || updateCheckPolicy.method == NetworkMethod.GET)
        require(updateCheckPolicy == null || updateCheckPolicy.remoteBookIdParameter != null)
        require(updateCheckPolicy == null || updateCheckPolicy.targetIdParameter == null)
        require(updateCheckPolicy == null || updateCheckPolicy.cursorParameter == null)
        require(updateCheckPolicy == null || updateCheckPolicy.redirects.isEmpty())
        require(updateCheckPolicy == null || origins.any { it.canonical == updateCheckPolicy.origin.canonical })
    }

    fun allowsCookies(origin: HttpsOrigin): Boolean =
        cookieMode == SourceCookieMode.SOURCE_SCOPED && cookieOrigins.any { it.canonical == origin.canonical }
}

data class HostHttpRequest(
    val url: URI,
    val method: NetworkMethod,
    val headers: Map<String, String>,
    val decode: DecodeMode,
    val body: ByteArray?,
    val referrer: URI?,
    val timeoutMs: Int,
    val maxResponseBytes: Int,
    /** Native only: invoked once after connection/TLS validation, immediately before HTTP bytes. */
    val nativeAcceptance: (suspend () -> Unit)? = null,
    /** Isolates background media fetches from the source document OkHttp dispatcher and pool. */
    val media: Boolean = false,
)

/**
 * Immutable response headers that retain each field occurrence while looking names up case-insensitively.
 *
 * This is deliberately transport-internal: extension-visible response headers are projected through the
 * gateway's explicit allowlist.
 */
class HostResponseHeaders private constructor(
    private val entries: List<Entry>,
) {
    data class Entry(val name: String, val value: String)

    init {
        entries.forEach { header ->
            require(header.name.isNotBlank() && '\r' !in header.name && '\n' !in header.name) {
                "Invalid response header name"
            }
            require('\u0000' !in header.value && '\r' !in header.value && '\n' !in header.value) {
                "Invalid response header value"
            }
        }
    }

    fun first(name: String): String? = entries.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value

    fun forEachValue(name: String, action: (String) -> Unit) {
        entries.forEach { header ->
            if (header.name.equals(name, ignoreCase = true)) action(header.value)
        }
    }

    internal fun exposedTo(allowedNames: Set<String>): Map<String, String> = buildMap {
        this@HostResponseHeaders.entries.forEach { header ->
            val normalized = header.name.lowercase(Locale.ROOT)
            if (normalized in allowedNames) putIfAbsent(normalized, header.value)
        }
    }

    companion object {
        private val EMPTY = HostResponseHeaders(emptyList())

        fun empty(): HostResponseHeaders = EMPTY
        fun of(vararg entries: Pair<String, String>): HostResponseHeaders =
            HostResponseHeaders(entries.map { (name, value) -> Entry(name, value) })

        fun fromEntries(entries: List<Entry>): HostResponseHeaders = HostResponseHeaders(entries.toList())
    }
}

/** Host-only transport result. Browser text is never represented by placeholder HTTP bytes. */
sealed interface HostTransportResponse {
    val status: Int
    val finalUrl: URI
    val headers: HostResponseHeaders
}

data class HostHttpResponse(
    override val status: Int,
    override val finalUrl: URI,
    override val headers: HostResponseHeaders,
    val bytes: ByteArray,
) : HostTransportResponse

class HostBrowserTextResponse(
    override val status: Int,
    override val finalUrl: URI,
    override val headers: HostResponseHeaders,
    val text: String,
) : HostTransportResponse {
    internal val utf8Bytes: Long = text.responseUtf8Size()

    /** Check before a browser transport can retain the page or renew credentials. */
    fun requireWithin(maxBytes: Int) = requireResponseTextSize(utf8Bytes, maxBytes)
}

/** Actual UTF-8 size without re-encoding; -1 means malformed UTF-16. */
fun String.responseUtf8Size(): Long {
    var bytes = 0L
    var index = 0
    while (index < length) {
        val char = this[index++]
        bytes += when {
            char.code <= 0x7f -> 1
            char.code <= 0x7ff -> 2
            char.isHighSurrogate() -> {
                if (index == length || !this[index++].isLowSurrogate()) return -1
                4
            }
            char.isLowSurrogate() -> return -1
            else -> 3
        }
    }
    return bytes
}

private fun requireResponseTextSize(bytes: Long, maxBytes: Int) {
    if (bytes < 0) throw HostNetworkException(HostNetworkError.DECODE)
    if (bytes > maxBytes) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
}

/** Opaque image response for host-owned media display; never exposed to extension code. */
data class HostMediaResponse(val bytes: ByteArray, val contentType: String)

/** Host-only transport. It never exposes an HTTP response, cookies, or streams to extension code. */
fun interface HostSourceTransport {
    suspend fun execute(request: HostHttpRequest): HostTransportResponse
}

/** Byte-first HTTP transport for ordinary native requests. */
fun interface HostHttpTransport : HostSourceTransport {
    override suspend fun execute(request: HostHttpRequest): HostHttpResponse
}
/**
 * Explicit native-only dependency. Implementations MUST make exactly one physical handoff per call,
 * never retry/replay (including alternate address pins), promptly abort I/O on coroutine cancellation,
 * and use only the gateway's captured credentials/identity. No browser, cache or ordinary fallback.
 * Ordinary HostHttpTransport implementations do NOT implicitly satisfy this contract.
 * A verified connection may be reused; route/TLS and captured request admission still apply to each call.
 * The transport never infers replay safety from GET/POST. Recovery belongs to the semantic read owner,
 * with one shared budget across native and verification attempts, not an OkHttp follow-up.
 * Invoke request.nativeAcceptance exactly once AFTER route admission and original-host TLS/hostname
 * validation, immediately BEFORE the first source HTTP byte (not proxy CONNECT control bytes).
 * A response without that acceptance is rejected by the gateway.
 */
fun interface HostNativeSingleHandoffTransport {
    suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse
}

/** Anonymous inert-resource GET with public-address and original-host TLS checks on every call. */
fun interface HostPublicResourceTransport {
    suspend fun executePublicResource(request: HostHttpRequest): HostHttpResponse
}

class HostNativeTransportUnavailableException : Exception("Native single-handoff transport unavailable")

class HostNativeCookieAuthorityUnavailableException : Exception("Native cookie authority unavailable")

class HostCookieMetadataRequiredException : Exception("Complete cookie metadata required")

enum class HostNetworkError {
    INVALID_REQUEST,
    DISALLOWED_ORIGIN,
    HEADER_DISALLOWED,
    BODY_LIMIT,
    RESPONSE_LIMIT,
    OFFLINE,
    TIMEOUT,
    CANCELLED,
    REDIRECT_LIMIT,
    REDIRECT_DISALLOWED,
    OFFLINE_MISS,
    DECODE,
    TRANSPORT,
}

class HostNetworkException(
    val error: HostNetworkError,
    val diagnosticId: String = UUID.randomUUID().toString(),
) : Exception(error.name)

/** One host-operation response, never HTTP cache authority. The caller re-admits its read lease. */
class HostNativeReadResponseSlot internal constructor(private val owner: HostNetworkGateway) : java.io.Closeable {
    private data class Accepted(val sourceId: String, val request: SourceNetworkRequest,
        val cookieRevision: Long, val response: SourceNetworkResponse)
    private var value: Accepted? = null
    private var admitted = false
    private var active = true

    @Synchronized internal fun take(gateway: HostNetworkGateway, sourceId: String,
        request: SourceNetworkRequest, cookieRevision: Long): SourceNetworkResponse? {
        val stored = value
        if (!active || gateway !== owner || !admitted || stored == null || stored.sourceId != sourceId ||
            stored.request != request || stored.cookieRevision != cookieRevision) { clear(); return null }
        admitted = false
        return stored.response
    }
    @Synchronized internal fun stage(gateway: HostNetworkGateway, sourceId: String, request: SourceNetworkRequest,
        cookieRevision: Long, response: SourceNetworkResponse) {
        if (active && gateway === owner) { value = Accepted(sourceId, request, cookieRevision, response); admitted = false }
        else clear()
    }
    /** Only after operation-specific classification, parsing and final publication admission succeed. */
    @Synchronized fun admitResponse(response: SourceNetworkResponse) {
        if (active && value?.response === response) admitted = true
    }
    @Synchronized fun hasAdmittedResponse(request: SourceNetworkRequest): Boolean =
        active && admitted && value?.request == request
    @Synchronized fun clear() { value = null; admitted = false }
    @Synchronized override fun close() { clear(); active = false }
}

/**
 * Validates all extension-controlled fields before a host transport runs. Last-good GET pages and
 * source-scoped cookies are namespaced by source identity and credential partition, not package
 * version; no request headers or raw bytes leave this class through [SourceNetworkResponse].
 */
class HostNetworkGateway(
    private val transport: HostSourceTransport,
    private val cache: HostNetworkCache? = InMemoryHostNetworkCache(),
    private val directActionTokens: DirectActionTokenRegistry = DirectActionTokenRegistry(),
    private val nativeSingleHandoff: HostNativeSingleHandoffTransport? = null,
    private val nativeCookieAuthorityKey: javax.crypto.SecretKey? = null,
    private val publicResourceTransport: HostPublicResourceTransport? = transport as? HostPublicResourceTransport,
) : java.io.Closeable {

    private val cookieJar = SourceCookieJar()
    val hasNativeSingleHandoffTransport: Boolean get() = nativeSingleHandoff != null
    val hasNativeCookieCustodySupport: Boolean get() = nativeSingleHandoff != null && nativeCookieAuthorityKey != null

    override fun close() { (transport as? java.io.Closeable)?.close() }

    fun nativeReadResponseSlot(): HostNativeReadResponseSlot = HostNativeReadResponseSlot(this)

    /** Legacy cookies remain ordinary-read-only; invalid supplied metadata never seeds guessed scope. */
    fun importSourceCookies(grant: SourceNetworkGrant, origin: HttpsOrigin, rawCookie: String, cookieInfo: List<String>?) {
        require(grant.allowsCookies(origin)) { "Cookie origin is not granted" }
        cookieJar.seed(grant, URI(origin.canonical), rawCookie,
            cookieInfo?.let { ScopedCookieMetadata.parse(origin, rawCookie, it) }, legacy = cookieInfo == null)
    }

    /** Pure prerequisite check, usable before permission/preparation without capturing custody. */
    fun requireCookieMetadata(grant: SourceNetworkGrant) = cookieJar.requireMetadata(grant)

    /** Capture once per credential-bound operation, never once per client or per request stage. */
    fun captureCookieCustody(grant: SourceNetworkGrant, operation: String, identityUrl: String,
        allowResponseEvolution: Boolean = false): ProtectedSourceCookieCustody {
        cookieJar.requireMetadata(grant)
        val key = nativeCookieAuthorityKey ?: throw HostNativeCookieAuthorityUnavailableException()
        val capturedCookies = cookieJar.captureRequestHeaders(grant, allowResponseEvolution)
        fun authorityFor(readOperation: String, uri: URI): String {
            val checked = parseAllowedUri(uri.toString(), grant)
            canonicalProtectedSegments(checked)
            val domain = when (readOperation) {
                "account.read" -> "tsuyomi-native-account-cookie-authority"
                "favorites.read" -> "tsuyomi-native-favorite-cookie-authority"
                "history.read" -> "tsuyomi-native-history-cookie-authority"
                else -> throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            }
            if (grant.protectedReadRules.none { it.operation == readOperation && it.initial.matches(checked) })
                throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(key) }
            fun field(value: String) {
                val bytes = value.encodeToByteArray()
                try {
                    for (shift in 24 downTo 0 step 8) mac.update((bytes.size ushr shift).toByte())
                    mac.update(bytes)
                } finally { bytes.fill(0) }
            }
            field("$domain-v${if (allowResponseEvolution) 3 else 1}")
            field(grant.sourceId)
            field(checked.asHttpsOrigin().canonical)
            field(checked.path.ifBlank { "/" })
            if (allowResponseEvolution) field(capturedCookies.anchor)
            else field(capturedCookies.expected(checked).orEmpty())
            return mac.doFinal().toHexString()
        }
        val identityUri = parseAllowedUri(identityUrl, grant)
        return ProtectedSourceCookieCustody(this, grant, authorityFor(operation, identityUri), capturedCookies.expected,
            capturedCookies.current, ::authorityFor, capturedCookies.lock, capturedCookies.validate,
            capturedCookies.revision, allowResponseEvolution, capturedCookies.storeResponse).also {
            // The durable identity scope is watched immediately, including before any network stage.
            it.watchRequest(identityUri)
        }
    }

    /** Only an identity-owned book/content read can mint this host-only header proof. */
    fun captureSourceMediaReferrer(grant: SourceNetworkGrant, context: ProtectedSourceRequestContext): ProtectedSourceMediaReferrer {
        if (grant.protectedReadRules.none { it === context.rule }) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        when (context.rule.operation) {
            "detail.read", "directory.read", "chapter.read" -> Unit
            else -> throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        context.validate(context.request)
        parseAllowedUri(context.request.url, grant).also(::canonicalProtectedSegments)
        return ProtectedSourceMediaReferrer(this, grant, context)
    }

    /** Public images never consult or mutate source cookies and never fall back to authenticated I/O. */
    suspend fun fetchPublicMedia(grant: SourceNetworkGrant, url: String, admission: suspend () -> Unit): HostMediaResponse {
        val publicTransport = publicResourceTransport ?: throw HostNetworkException(HostNetworkError.TRANSPORT)
        fun target(value: String): URI {
            val uri = runCatching { URI(value) }.getOrNull() ?: throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            if (!uri.scheme.equals("https", true) || uri.host.isNullOrBlank() || uri.userInfo != null ||
                uri.fragment != null || uri.port !in -1..65535 || uri.port == 0 || value.length > 8192)
                throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            return uri
        }
        var current = target(url)
        repeat(MAX_REDIRECTS + 1) { redirects ->
            admission()
            val response = try {
                publicTransport.executePublicResource(HostHttpRequest(current, NetworkMethod.GET,
                    mapOf("Accept" to "image/jpeg,image/png;q=0.9,image/webp;q=0.9"), DecodeMode.AUTO,
                    null, null, grant.requestTimeoutMs, grant.maxResponseBytes, media = true))
            } catch (failure: HostNetworkException) { throw failure }
            catch (failure: Throwable) { throwTransportFailure(failure) }
            admission()
            if (response.finalUrl != current) throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
            if (response.status in 300..399) {
                if (redirects == MAX_REDIRECTS) throw HostNetworkException(HostNetworkError.REDIRECT_LIMIT)
                val locations = mutableListOf<String>()
                response.headers.forEachValue("location", locations::add)
                if (locations.size != 1) throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                current = target(current.resolve(locations.single()).toString())
                return@repeat
            }
            if (response.status !in 200..299) throw HostNetworkException(HostNetworkError.TRANSPORT)
            if (response.bytes.size > grant.maxResponseBytes) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
            val type = response.headers.first("content-type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            if (type !in setOf("image/jpeg", "image/png", "image/webp")) throw HostNetworkException(HostNetworkError.DECODE)
            admission()
            return HostMediaResponse(response.bytes, requireNotNull(type))
        }
        throw HostNetworkException(HostNetworkError.REDIRECT_LIMIT)
    }

    /**
     * Fetches one display image through the same source-scoped cookie and verified-identity transport
     * as source documents. Callers provide only a manifest-granted HTTPS URL and canonical referrer.
     */
    suspend fun fetchMedia(grant: SourceNetworkGrant, url: String, referrerUrl: String?): HostMediaResponse =
        fetchMediaOwned(grant, url, referrerUrl, null) {}

    /** Captured native media still cannot target or redirect into any protected surface. */
    suspend fun fetchSourceMedia(grant: SourceNetworkGrant, url: String, referrerUrl: String?,
        referrerProof: ProtectedSourceMediaReferrer?, admission: suspend () -> Unit): HostMediaResponse =
        fetchMediaOwned(grant, url, referrerUrl, referrerProof, admission)

    private suspend fun fetchMediaOwned(grant: SourceNetworkGrant, url: String, referrerUrl: String?,
        referrerProof: ProtectedSourceMediaReferrer?, admission: suspend () -> Unit): HostMediaResponse {
        admission()
        var current = parseAllowedUri(url, grant)
        val credentialOrigin = current.asHttpsOrigin()
        val referrer = referrerUrl?.let { parseAllowedUri(it, grant) }
        fun validateReferrer() {
            if (referrerProof == null) {
                referrer?.let { validateProtectedReferrer(grant, it, current) }
            } else if (referrerProof.gateway !== this || referrerProof.grant !== grant ||
                referrerProof.context.request.url != referrerUrl ||
                grant.protectedReadRules.none { it === referrerProof.context.rule }) {
                throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            }
        }
        denyProtectedSurface(grant, current)
        validateReferrer()
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            admission()
            val response = try {
                transport.execute(
                    HostHttpRequest(
                        url = current,
                        method = NetworkMethod.GET,
                        headers = mapOf("Accept" to "image/jpeg,image/png;q=0.9,image/webp;q=0.9") + cookieJar.requestHeader(grant, current),
                        decode = DecodeMode.AUTO,
                        body = null,
                        referrer = referrer?.takeIf { it.asHttpsOrigin() == current.asHttpsOrigin() },
                        timeoutMs = grant.requestTimeoutMs,
                        maxResponseBytes = grant.maxResponseBytes,
                        media = true,
                    ),
                ) as? HostHttpResponse ?: throw HostNetworkException(HostNetworkError.DECODE)
            } catch (error: HostNetworkException) {
                throw error
            } catch (error: Throwable) {
                throwTransportFailure(error)
            }
            admission()
            if (response.finalUrl != current) throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
            cookieJar.store(grant, current, response.headers)
            if (response.status in 300..399) {
                if (redirectCount == MAX_REDIRECTS) throw HostNetworkException(HostNetworkError.REDIRECT_LIMIT)
                val location = response.headers.first("location")
                    ?: throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                current = parseAllowedUri(current.resolve(location).toString(), grant)
                if (current.asHttpsOrigin() != credentialOrigin) throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                denyProtectedSurface(grant, current)
                validateReferrer()
                return@repeat
            }
            if (response.status !in 200..299) throw HostNetworkException(HostNetworkError.TRANSPORT)
            if (response.bytes.size > grant.maxResponseBytes) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
            val contentType = response.headers.first("content-type")
                ?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (contentType != "image/jpeg" && contentType != "image/png" && contentType != "image/webp") {
                throw HostNetworkException(HostNetworkError.DECODE)
            }
            admission()
            return HostMediaResponse(response.bytes, contentType)
        }
        throw HostNetworkException(HostNetworkError.REDIRECT_LIMIT)
    }
    /** Holds the same lane as ordinary requests throughout decision, native mutation and readback. */
    suspend fun <T> protectedTransaction(grant: SourceNetworkGrant, admission: suspend () -> Unit,
        cookieCustody: ProtectedSourceCookieCustody? = null,
        block: suspend (ProtectedSourceTransaction) -> T): T = SourceRequestLanes.run(grant.sourceId) {
        val nativeTransport = nativeSingleHandoff ?: throw HostNativeTransportUnavailableException()
        cookieCustody?.requireOwner(this, grant)
        cookieCustody?.admit()
        admission()
        cookieCustody?.admit()
        var mutated = false
        val session = ProtectedSourceTransaction { rule, target, suppliedHeaders, suppliedBody, contentType, decodeMode, referrerUrl, redirectUrls, acceptance ->
            val declaredMutation = rule.mutation && rule.redirects.isEmpty() &&
                (rule.referrer == null || rule.referrer.origin.canonical == rule.initial.origin.canonical) &&
                grant.protectedMutationRules.any {
                    it.origin.canonical == rule.initial.origin.canonical && it.method == rule.method
                }
            if (!declaredMutation && grant.protectedNativeRules.none { it === rule }) {
                throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            }
            var url = parseAllowedUri(target, grant)
            canonicalProtectedSegments(url)
            if (!rule.initial.matches(url)) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            val referrer = referrerUrl?.let { parseAllowedUri(it, grant).also { uri -> canonicalProtectedSegments(uri) } }
            if ((referrer == null) != (rule.referrer == null) || referrer != null && !requireNotNull(rule.referrer).matches(referrer)) {
                throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            }
            if (redirectUrls.size != rule.redirects.size || redirectUrls.size > MAX_REDIRECTS) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            redirectUrls.zip(rule.redirects).forEach { (value, surface) ->
                val uri = parseAllowedUri(value, grant); canonicalProtectedSegments(uri)
                if (!surface.matches(uri)) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            }
            val headers = suppliedHeaders.toMap()
            val names = headers.keys.map { it.lowercase(Locale.ROOT) }
            if (names.size != names.toSet().size || names.toSet() != rule.headerNames ||
                headers.any { (name, value) -> name.any { it.code < 33 || it.code > 126 } || value.any { Character.isISOControl(it) } }) {
                throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
            }
            val body = suppliedBody?.copyOf()
            try {
                if (body != null && body.size > MAX_BODY_BYTES || rule.method == NetworkMethod.GET && (body != null || contentType != null)) {
                    throw HostNetworkException(HostNetworkError.BODY_LIMIT)
                }
                if (contentType != null && (contentType.any { it.code < 32 || it.code == 127 } ||
                    !(contentType.startsWith("application/x-www-form-urlencoded; charset=") || contentType.startsWith("multipart/form-data; boundary=")))) {
                    throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
                }
                var method = rule.method
                val responseLimit = minOf(grant.maxResponseBytes, rule.maxResponseBytes ?: grant.maxResponseBytes)
                var currentBody = body
                var result: SourceNetworkResponse? = null
                for (hop in 0..redirectUrls.size) {
                    admission()
                    cookieCustody?.admit()
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (hop == 0 && rule.mutation) {
                        if (mutated) throw HostNetworkException(HostNetworkError.CANCELLED)
                        // Reserve the sole attempt; a failed dial can never select another pin/retry.
                        mutated = true
                    }
                    var physicallyAccepted = false
                    var acceptedCookieRevision = -1L
                    var admissionFailure: Throwable? = null
                    val preparedCookies = cookieCustody?.prepareRequest(url)
                    val requestCookies = preparedCookies?.headers ?: cookieJar.requestHeader(grant, url)
                    val response = try {
                        nativeTransport.executeSingleHandoff(HostHttpRequest(url, method,
                            headers + (if (currentBody != null && contentType != null) mapOf("Content-Type" to contentType) else emptyMap()) + requestCookies,
                            decodeMode, currentBody, referrer, grant.requestTimeoutMs, responseLimit, nativeAcceptance = {
                                try {
                                    if (physicallyAccepted) throw HostNetworkException(HostNetworkError.CANCELLED)
                                    admission()
                                    preparedCookies?.accept()
                                    if (hop == 0 && rule.mutation) acceptance()
                                    acceptedCookieRevision = preparedCookies?.accept() ?: -1L
                                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                    physicallyAccepted = true
                                } catch (error: Throwable) {
                                    if (error !is HostRequestDeadlineExceeded) admissionFailure = error
                                    throw error
                                }
                            }))
                    } catch (error: Throwable) {
                        cookieCustody?.invalidate()
                        admissionFailure?.let { throw it }
                        throwTransportFailure(error)
                    }
                    admissionFailure?.let { error ->
                        cookieCustody?.storeResponse(url, response.headers, acceptedCookieRevision, complete = false)
                        throw error
                    }
                    if (!physicallyAccepted || response.finalUrl != url) {
                        cookieCustody?.storeResponse(url, response.headers, acceptedCookieRevision, complete = false)
                        throw HostNetworkException(if (!physicallyAccepted) HostNetworkError.INVALID_REQUEST else HostNetworkError.REDIRECT_DISALLOWED)
                    }
                    var mediaHeaders = 0
                    response.headers.forEachValue("content-type") { mediaHeaders++ }
                    if (mediaHeaders > 1) {
                        cookieCustody?.storeResponse(url, response.headers, acceptedCookieRevision, complete = false)
                        throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                    }
                    try {
                        admission()
                    } catch (error: Throwable) {
                        if (cookieCustody == null) cookieJar.store(grant, url, response.headers)
                        else cookieCustody.storeResponse(url, response.headers, acceptedCookieRevision, complete = false)
                        throw error
                    }
                    val isRedirect = response.status in 300..399
                    val decoded = storeBoundedResponse(grant, response, cookieCustody, acceptedCookieRevision) {
                        if (response.status !in 100..599) throw HostNetworkException(HostNetworkError.TRANSPORT)
                        boundedResponseText(response, decodeMode, responseLimit, readNativeText = !isRedirect,
                            strictDeclaredCharset = !isRedirect)
                    }
                    if (isRedirect) {
                        // A mutation redirect is uncertainty; never follow/replay it.
                        val location = response.headers.first("location") ?: throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                        val next = parseAllowedUri(url.resolve(location).toString(), grant)
                        canonicalProtectedSegments(next)
                        if (rule.mutation || next.toString() != redirectUrls.getOrNull(hop) || response.status in 307..308 && method == NetworkMethod.POST) {
                            throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                        }
                        url = next; method = NetworkMethod.GET; currentBody = null
                    } else {
                        checkNotNull(decoded)
                        result = SourceNetworkResponse(response.status, url.toString(), response.headers.exposedTo(EXPOSED_RESPONSE_HEADERS),
                            decoded.text, null, decoded.mode, NetworkCacheState.BYPASSED, UUID.randomUUID().toString())
                        break
                    }
                }
                result ?: throw HostNetworkException(HostNetworkError.REDIRECT_LIMIT)
            } finally { body?.fill(0) }
        }
        try {
            val result = block(session)
            cookieCustody?.admit()
            result
        } catch (error: Throwable) {
            cookieCustody?.invalidate()
            throw error
        } finally { session.retire() }
    }


    suspend fun request(
        grant: SourceNetworkGrant,
        request: SourceNetworkRequest,
        operationContext: SourceOperationContext? = null,
        protectedContext: ProtectedSourceRequestContext? = null,
        cookieCustody: ProtectedSourceCookieCustody? = null,
        responseSlot: HostNativeReadResponseSlot? = null,
        admission: suspend () -> Unit = {},
    ): SourceNetworkResponse {
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.REQUEST_POLICY)
        cookieCustody?.requireOwner(this, grant)
        if (cookieCustody != null && protectedContext == null) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        validateProtectedRequest(grant, request, protectedContext)
        if (protectedContext == null) validateOperationBoundary(grant, request, operationContext)
        else if (operationContext != null) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        val uri = parseAllowedUri(request.url, grant)
        val referrer = request.referrerUrl?.let { parseAllowedUri(it, grant) }
        val body = requestBody(request)
        val cacheKey = if (cache == null || request.cache == NetworkCacheMode.NETWORK_ONLY) null else cacheKey(grant, request, uri)
        trace?.pass(SourceReadTrace.Stage.REQUEST_POLICY)
        if (request.cache == NetworkCacheMode.OFFLINE_ONLY) {
            val cached = cacheKey?.let { replay(grant, it) } ?: throw HostNetworkException(HostNetworkError.OFFLINE_MISS)
            return cached.copy(cacheState = NetworkCacheState.STALE_OFFLINE)
        }
        val replayKey = cacheKey.takeIf { request.cache == NetworkCacheMode.DEFAULT }
        val cached = replayKey?.let { replay(grant, it) }
        if (cached != null) {
            return cached.copy(cacheState = NetworkCacheState.FRESH)
        }
        var fill: HostNetworkRefresh? = null
        return try {
            // Order misses like explicit refreshes, before either can wait in the source lane.
            if (replayKey != null && cache != null) cacheIo { fill = cache.beginRefresh(replayKey) }
            trace?.begin(SourceReadTrace.Stage.LANE_WAIT)
            SourceRequestLanes.run(grant.sourceId) {
                trace?.pass(SourceReadTrace.Stage.LANE_WAIT)
                trace?.begin(SourceReadTrace.Stage.LANE_ADMISSION)
                admission()
                cookieCustody?.admit()
                trace?.pass(SourceReadTrace.Stage.LANE_ADMISSION)
                // Independently validate the current native operation before inspecting a same-action response.
                val reusable = responseSlot.takeIf { protectedContext != null && cookieCustody == null &&
                    request.method == NetworkMethod.GET && request.cache == NetworkCacheMode.NETWORK_ONLY &&
                    request.semanticCacheKey == null && protectedContext.redirects.isEmpty() }
                val cookieRevision = reusable?.let { SourceCookieJar.ResponseRevision(cookieJar.revision(grant)) }
                if (reusable != null) {
                    reusable.take(this, grant.sourceId, request, requireNotNull(cookieRevision?.value))?.let { accepted ->
                        admission()
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (cookieRevision?.value == cookieJar.revision(grant) && fitsResponseText(grant, accepted)) return@run accepted
                        reusable.clear()
                    }
                } else responseSlot?.clear()
                val current = replayKey?.let { replay(grant, it) }
                if (current != null) {
                    return@run current.copy(cacheState = NetworkCacheState.FRESH)
                }
                val value = executeFollowingRedirects(
                    grant = grant,
                    initialUrl = uri,
                    request = request,
                    headers = allowedHeaders(request.headers),
                    body = body,
                    referrer = referrer,
                    operationContext = operationContext,
                    protectedContext = protectedContext,
                    cookieCustody = cookieCustody,
                    admission = admission,
                    responseCookieRevision = cookieRevision,
                )
                admission()
                val storedCookieRevision = cookieRevision?.value
                if (reusable != null && !value.isChallengePage && value.status == 200 && value.finalUrl == request.url &&
                    storedCookieRevision != null && storedCookieRevision == cookieJar.revision(grant)) {
                    // Own Set-Cookie storage advances this proof; unrelated writes never do.
                    reusable.stage(this, grant.sourceId, request, storedCookieRevision, value)
                } else responseSlot?.clear()
                if (replayKey != null && cache != null && !value.isChallengePage) {
                    cacheIo { requireNotNull(fill).publish { cache.put(replayKey, value) } }
                }
                value
            }
        } catch (error: Throwable) {
            responseSlot?.clear()
            cookieCustody?.invalidate()
            throw error
        } finally {
            fill?.close()
        }
    }

    private suspend inline fun <T> cacheIo(crossinline block: () -> T): T =
        if (cache is InMemoryHostNetworkCache) block() else withContext(Dispatchers.IO) { block() }

    fun beginRefresh(grant: SourceNetworkGrant, request: SourceNetworkRequest): HostNetworkRefresh? {
        val backing = cache ?: return null
        val key = cacheKey(grant, request, parseAllowedUri(request.url, grant)) ?: return null
        return backing.beginRefresh(key)
    }

    fun rememberLastGood(grant: SourceNetworkGrant, request: SourceNetworkRequest, response: SourceNetworkResponse,
        refresh: HostNetworkRefresh?) {
        val backing = cache ?: return
        if (request.method == NetworkMethod.POST || response.isChallengePage || response.text.isNullOrEmpty() ||
            response.cacheState == NetworkCacheState.FRESH || response.cacheState == NetworkCacheState.STALE_OFFLINE ||
            !fitsResponseText(grant, response)) return
        val uri = parseAllowedUri(request.url, grant)
        denyProtectedSurface(grant, uri)
        val key = cacheKey(grant, request, uri) ?: return
        denyProtectedSurface(grant, parseAllowedUri(response.finalUrl, grant))
        // Only a separate transport (e.g. browser recovery) can fill an ordinary miss here.
        // It must not displace a success that arrived while classification was running.
        requireNotNull(refresh).publish {
            if (request.cache == NetworkCacheMode.DEFAULT) backing.putIfAbsent(key, response)
            else backing.put(key, response)
        }
    }

    fun forgetLastGood(grant: SourceNetworkGrant, request: SourceNetworkRequest, rejected: SourceNetworkResponse) {
        if (cache == null || rejected.isChallengePage) return
        val key = cacheKey(grant, request, parseAllowedUri(request.url, grant)) ?: return
        cache.removeIfSame(key, rejected)
    }

    private fun fitsResponseText(grant: SourceNetworkGrant, response: SourceNetworkResponse): Boolean {
        val text = response.text ?: return false
        return response.bytes == null && text.responseUtf8Size() in 0L..grant.maxResponseBytes.toLong()
    }

    private suspend fun replay(grant: SourceNetworkGrant, key: HostNetworkCacheKey): SourceNetworkResponse? {
        val backing = cache ?: return null
        val response = cacheIo { backing.get(key) } ?: return null
        denyProtectedSurface(grant, parseAllowedUri(response.finalUrl, grant))
        return response.takeIf { fitsResponseText(grant, it) }
    }

    private fun parseAllowedUri(value: String, grant: SourceNetworkGrant): URI {
        val uri = runCatching { URI(value) }.getOrElse { throw HostNetworkException(HostNetworkError.INVALID_REQUEST) }
        if (!uri.isAbsolute || !uri.scheme.equals("https", true) || uri.userInfo != null || uri.host.isNullOrBlank()) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        val origin = runCatching { HttpsOrigin("https://${uri.host}${if (uri.port in 1..65535 && uri.port != 443) ":${uri.port}" else ""}") }
            .getOrElse { throw HostNetworkException(HostNetworkError.INVALID_REQUEST) }
        if (grant.origins.none { it.canonical == origin.canonical }) {
            throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
        }
        return uri
    }

    private suspend fun executeFollowingRedirects(
        grant: SourceNetworkGrant,
        initialUrl: URI,
        request: SourceNetworkRequest,
        headers: Map<String, String>,
        body: ByteArray?,
        referrer: URI?,
        operationContext: SourceOperationContext?,
        protectedContext: ProtectedSourceRequestContext?,
        cookieCustody: ProtectedSourceCookieCustody?,
        admission: suspend () -> Unit,
        responseCookieRevision: SourceCookieJar.ResponseRevision? = null,
    ): SourceNetworkResponse {
        val trace = SourceReadTrace.current()
        val nativeUpdate = protectedContext?.rule?.operation == "update.check"
        val nativeReadTransport = if (protectedContext != null)
            nativeSingleHandoff ?: throw HostNativeTransportUnavailableException() else null
        if (nativeUpdate && requireNotNull(protectedContext).redirects.isNotEmpty()) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        if (operationContext?.kind in setOf(SourceOperationKind.REMOTE_LIBRARY_ADD, SourceOperationKind.REMOTE_LIBRARY_REMOVE, SourceOperationKind.REMOTE_LIBRARY_MOVE)) {
            val context = requireNotNull(operationContext)
            directActionTokens.accept(
                sourceId = grant.sourceId,
                remoteBookId = requireNotNull(context.remoteBookId),
                token = requireNotNull(context.directActionToken),
            )
        }
        var url = initialUrl
        var method = request.method
        var currentBody = body
        var currentReferrer = referrer
        var currentRedirect: RemoteOperationRedirectPolicy? = null
        var redirects = 0
        while (true) {
            admission()
            cookieCustody?.admit()
            if (protectedContext != null) {
                if (redirects == 0) validateProtectedRequest(grant, request, protectedContext)
                else if (url.toString() != protectedContext.redirects.getOrNull(redirects - 1) || method != NetworkMethod.GET) {
                    throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                }
            } else if (redirects == 0) {
                validateOperationBoundary(grant, request.copy(url = url.toString()), operationContext)
            } else if (operationContext != null) {
                val redirect = currentRedirect ?: throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                if (method != redirect.method) throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                val expectedReferrer = redirect.referrerPath?.let { URI(redirect.origin.canonical + it) }
                if (currentReferrer != expectedReferrer) throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                validateProtectedSurfaces(
                    grant,
                    request.copy(
                        url = url.toString(),
                        method = method,
                        form = request.form.takeIf { method == NetworkMethod.POST },
                        utf8Body = request.utf8Body.takeIf { method == NetworkMethod.POST },
                        referrerUrl = currentReferrer?.toString(),
                    ),
                    operationContext,
                )
            } else {
                validateOperationBoundary(
                    grant,
                    request.copy(
                        url = url.toString(),
                        method = method,
                        form = request.form.takeIf { method == NetworkMethod.POST },
                        utf8Body = request.utf8Body.takeIf { method == NetworkMethod.POST },
                        referrerUrl = currentReferrer?.toString(),
                    ),
                    null,
                )
            }
            var physicallyAccepted = false
            var acceptedCookieRevision = -1L
            var admissionFailure: Throwable? = null
            trace?.begin(SourceReadTrace.Stage.REQUEST_COOKIE_CUSTODY)
            val preparedCookies = cookieCustody?.prepareRequest(url)
            val requestCookies = preparedCookies?.headers ?: cookieJar.requestHeader(grant, url)
            trace?.pass(SourceReadTrace.Stage.REQUEST_COOKIE_CUSTODY)
            val response = try {
                val physicalRequest = HostHttpRequest(
                        url = url,
                        method = method,
                        headers = headers + requestCookies,
                        decode = request.decode,
                        body = currentBody,
                        referrer = currentReferrer,
                        timeoutMs = grant.requestTimeoutMs,
                        maxResponseBytes = grant.maxResponseBytes,
                        nativeAcceptance = if (nativeReadTransport != null) ({
                            try {
                                if (physicallyAccepted) throw HostNetworkException(HostNetworkError.CANCELLED)
                                admission()
                                acceptedCookieRevision = preparedCookies?.accept() ?: -1L
                                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                physicallyAccepted = true
                            } catch (error: Throwable) {
                                if (error !is HostRequestDeadlineExceeded) admissionFailure = error
                                throw error
                            }
                        }) else null,
                    )
                SourceReadTrace.handoff {
                    if (nativeReadTransport != null) nativeReadTransport.executeSingleHandoff(physicalRequest)
                    else {
                        try { admission() }
                        catch (error: Throwable) { admissionFailure = error; throw error }
                        transport.execute(physicalRequest)
                    }
                }
            } catch (error: Throwable) {
                cookieCustody?.invalidate()
                trace?.failure(SourceReadTrace.reason(admissionFailure ?: error))
                admissionFailure?.let { throw it }
                if (error is HostNetworkException) throw error
                throwTransportFailure(error)
            }
            admissionFailure?.let { error ->
                cookieCustody?.storeResponse(url, response.headers, acceptedCookieRevision, complete = false)
                throw error
            }
            if (nativeReadTransport != null && !physicallyAccepted || response.finalUrl != url) {
                cookieCustody?.storeResponse(url, response.headers, acceptedCookieRevision, complete = false)
                throw HostNetworkException(if (nativeReadTransport != null && !physicallyAccepted)
                    HostNetworkError.INVALID_REQUEST else HostNetworkError.REDIRECT_DISALLOWED)
            }
            val location = if (response.status in REDIRECT_STATUSES) response.headers.first("location") else null
            val observeRedirect = protectedContext?.rule?.observeRedirect == true
            val returnsBody = location == null || observeRedirect
            trace?.begin(SourceReadTrace.Stage.RESPONSE_COOKIE_CUSTODY)
            try {
                admission()
            } catch (error: Throwable) {
                if (cookieCustody == null) cookieJar.store(grant, url, response.headers)
                else cookieCustody.storeResponse(url, response.headers, acceptedCookieRevision, complete = false)
                throw error
            }
            val readNativeText = returnsBody
            val decoded = storeBoundedResponse(grant, response, cookieCustody, acceptedCookieRevision, responseCookieRevision) {
                if (response.status !in 100..599) throw HostNetworkException(HostNetworkError.TRANSPORT)
                if (readNativeText) trace?.begin(SourceReadTrace.Stage.DECODE)
                boundedResponseText(response, request.decode, grant.maxResponseBytes, readNativeText)
                    .also { if (readNativeText) trace?.pass(SourceReadTrace.Stage.DECODE) }
            }
            trace?.pass(SourceReadTrace.Stage.RESPONSE_COOKIE_CUSTODY)
            val finalUrl = if (returnsBody) parseAllowedUri(response.finalUrl.toString(), grant) else url
            val observedRedirect = if (observeRedirect && location != null) {
                // Never followed: the single same-origin Location is returned only as evidence.
                var locations = 0
                response.headers.forEachValue("location") { locations++ }
                val observed = runCatching { finalUrl.resolve(location) }.getOrNull()
                if (locations != 1 || observed == null || observed.userInfo != null || !observed.scheme.equals("https", true) ||
                    observed.host == null || observed.port !in -1..65535 || observed.port == 0 ||
                    observed.asHttpsOrigin().canonical != url.asHttpsOrigin().canonical) {
                    throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                }
                observed.toString()
            } else null
            if (returnsBody) {
                checkNotNull(decoded)
                return SourceNetworkResponse(
                    status = response.status,
                    finalUrl = finalUrl.toString(),
                    headers = response.headers.exposedTo(EXPOSED_RESPONSE_HEADERS),
                    text = decoded.text,
                    bytes = null,
                    decodeUsed = decoded.mode,
                    cacheState = when (request.cache) {
                        NetworkCacheMode.NETWORK_ONLY -> NetworkCacheState.BYPASSED
                        NetworkCacheMode.VALIDATE -> NetworkCacheState.VALIDATED
                        else -> NetworkCacheState.MISS
                    },
                    diagnosticId = UUID.randomUUID().toString(),
                    observedRedirect = observedRedirect,
                    isChallengePage = response.headers.first("cf-mitigated")?.trim()?.equals("challenge", ignoreCase = true) == true,
                )
            }
            if (++redirects > MAX_REDIRECTS) throw HostNetworkException(HostNetworkError.REDIRECT_LIMIT)
            val redirectTarget = runCatching { url.resolve(checkNotNull(location)) }
                .getOrElse { throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED) }
            url = try {
                parseAllowedUri(redirectTarget.toString(), grant)
            } catch (_: HostNetworkException) {
                upgradeLegacyHttpRedirect(url, redirectTarget, method, grant)
                    ?: throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
            }
            if (protectedContext != null) {
                if (url.toString() != protectedContext.redirects.getOrNull(redirects - 1)) {
                    throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                }
                method = NetworkMethod.GET
                currentBody = null
            } else if (operationContext != null) {
                val redirect = operationContext.redirectFor(url)
                    ?: throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                if (response.status in 307..308 && redirect.method != method) {
                    throw HostNetworkException(HostNetworkError.REDIRECT_DISALLOWED)
                }
                currentRedirect = redirect
                method = redirect.method
                currentBody = null
                currentReferrer = redirect.referrerPath?.let { path -> URI(redirect.origin.canonical + path) }
            } else if (response.status == 303 || method == NetworkMethod.POST && response.status in 301..302) {
                method = NetworkMethod.GET
                currentBody = null
            }
        }
    }

    /**
     * Some legacy sites redirect an HTTPS document to an HTTP login URL on the same host. The host
     * never sends that HTTP request: a signed default-port HTTPS web-login grant may map it back to
     * HTTPS before transport. All authority, path and query checks still apply to the upgraded URL.
     */
    private fun upgradeLegacyHttpRedirect(
        current: URI,
        target: URI,
        method: NetworkMethod,
        grant: SourceNetworkGrant,
    ): URI? {
        if (method !in setOf(NetworkMethod.GET, NetworkMethod.HEAD) ||
            !target.isAbsolute ||
            !target.scheme.equals("http", ignoreCase = true) ||
            target.userInfo != null ||
            target.host.isNullOrBlank() ||
            target.port !in setOf(-1, 80) ||
            !target.host.equals(current.host, ignoreCase = true)
        ) {
            return null
        }
        val declared = grant.legacyHttpRedirectOrigins.singleOrNull { origin ->
            val uri = URI(origin.canonical)
            uri.port in setOf(-1, 443) && uri.host.equals(target.host, ignoreCase = true)
        } ?: return null
        return URI(
            buildString {
                append(declared.canonical)
                append(target.rawPath.orEmpty())
                target.rawQuery?.let { append('?').append(it) }
            },
        )
    }
    private fun validateOperationBoundary(
        grant: SourceNetworkGrant,
        request: SourceNetworkRequest,
        operationContext: SourceOperationContext?,
    ) {
        when (operationContext?.kind) {
            SourceOperationKind.REMOTE_LIBRARY_READ -> {
                if (grant.remoteReadPolicy != operationContext.policy || request.cache != NetworkCacheMode.NETWORK_ONLY) {
                    throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                }
                operationContext.validate(request)
                return
            }
            SourceOperationKind.REMOTE_LIBRARY_TARGETS -> {
                if (grant.remoteTargetsPolicy != operationContext.policy || request.cache != NetworkCacheMode.NETWORK_ONLY) {
                    throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                }
                operationContext.validate(request)
                return
            }
            SourceOperationKind.UPDATE_CHECK -> {
                if (grant.updateCheckPolicy != operationContext.policy || request.cache != NetworkCacheMode.NETWORK_ONLY ||
                    request.method != NetworkMethod.GET || request.form != null || request.utf8Body != null
                ) {
                    throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                }
                operationContext.validate(request)
                validateProtectedSurfaces(grant, request, operationContext)
                return
            }
            SourceOperationKind.REMOTE_LIBRARY_ADD -> {
                if (grant.remoteAddPolicy != operationContext.policy || request.cache != NetworkCacheMode.NETWORK_ONLY) {
                    throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                }
                operationContext.validate(request)
                return
            }
            SourceOperationKind.REMOTE_LIBRARY_REMOVE -> {
                if (grant.remoteRemovePolicy != operationContext.policy || request.cache != NetworkCacheMode.NETWORK_ONLY) {
                    throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                }
                operationContext.validate(request)
                return
            }
            SourceOperationKind.REMOTE_LIBRARY_MOVE -> {
                if (grant.remoteMovePolicy != operationContext.policy || request.cache != NetworkCacheMode.NETWORK_ONLY) {
                    throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                }
                operationContext.validate(request)
                return
            }
            else -> Unit
        }
        validateProtectedSurfaces(grant, request, operationContext)
        operationContext?.validate(request)
    }
    private fun throwTransportFailure(error: Throwable): Nothing = when (error) {
        is HostNetworkException, is CancellationException, is SecurityException, is Error -> throw error
        else -> throw HostNetworkException(HostNetworkError.TRANSPORT)
    }


    private fun validateProtectedSurfaces(
        grant: SourceNetworkGrant,
        request: SourceNetworkRequest,
        operationContext: SourceOperationContext?,
    ) {
        denyProtectedSurface(grant, URI(request.url))
        request.referrerUrl?.let { validateProtectedReferrer(grant, URI(it), URI(request.url)) }
        if (operationContext?.kind != SourceOperationKind.REMOTE_LIBRARY_READ && grant.remoteReadPolicy?.matchesSurface(request) == true) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        if (operationContext?.kind != SourceOperationKind.REMOTE_LIBRARY_TARGETS && grant.remoteTargetsPolicy?.matchesSurface(request) == true) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        if (operationContext?.kind != SourceOperationKind.REMOTE_LIBRARY_ADD && grant.remoteAddPolicy?.matchesSurface(request) == true) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        if (operationContext?.kind != SourceOperationKind.REMOTE_LIBRARY_REMOVE && grant.remoteRemovePolicy?.matchesSurface(request) == true) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        if (operationContext?.kind != SourceOperationKind.REMOTE_LIBRARY_MOVE && grant.remoteMovePolicy?.matchesSurface(request) == true) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
    }

    private fun RemoteOperationRequestPolicy.matchesSurface(request: SourceNetworkRequest): Boolean {
        val uri = runCatching { URI(request.url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", true) || uri.host.isNullOrBlank()) return false
        val requestOrigin = runCatching {
            HttpsOrigin("https://${uri.host}${if (uri.port in 1..65535 && uri.port != 443) ":${uri.port}" else ""}")
        }.getOrNull() ?: return false
        if (uri.path == path && requestOrigin.canonical == origin.canonical) return true
        return redirects.any { redirect ->
            uri.path == redirect.path && requestOrigin.canonical == redirect.origin.canonical
        }
    }

    private fun denyProtectedSurface(grant: SourceNetworkGrant, uri: URI) {
        if (grant.protectedSurfaces.isEmpty()) return
        canonicalProtectedSegments(uri)
        if (grant.protectedSurfaces.any { it.matches(uri) }) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
    }

    private fun validateProtectedReferrer(grant: SourceNetworkGrant, referrer: URI, target: URI) {
        if (grant.protectedSurfaces.isEmpty()) return
        canonicalProtectedSegments(referrer)
        if (grant.protectedSurfaces.none { it.matches(referrer) }) return
        val sameOrigin = referrer.scheme.equals(target.scheme, ignoreCase = true) && referrer.host.equals(target.host, ignoreCase = true) &&
            (if (referrer.port == -1) 443 else referrer.port) == (if (target.port == -1) 443 else target.port)
        if (referrer.toString() !in grant.protectedReadRootReferrers || !sameOrigin) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
    }

    private fun validateProtectedRequest(grant: SourceNetworkGrant, request: SourceNetworkRequest, context: ProtectedSourceRequestContext?) {
        if (context == null) {
            val uri = runCatching { URI(request.url) }.getOrElse { throw HostNetworkException(HostNetworkError.INVALID_REQUEST) }
            denyProtectedSurface(grant, uri)
            request.referrerUrl?.let { value ->
                val referrer = runCatching { URI(value) }.getOrElse { throw HostNetworkException(HostNetworkError.INVALID_REQUEST) }
                validateProtectedReferrer(grant, referrer, uri)
            }
            return
        }
        if (grant.protectedReadRules.none { it === context.rule }) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        context.validate(request)
    }

    private fun allowedHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.size > 32) throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
        return buildMap {
            headers.forEach { (name, value) ->
                val normalized = name.lowercase()
                if ('\u0000' in name || '\u0000' in value || normalized !in REQUEST_HEADER_ALLOWLIST) {
                    throw HostNetworkException(HostNetworkError.HEADER_DISALLOWED)
                }
                put(normalized, value)
            }
        }
    }

    private fun requestBody(request: SourceNetworkRequest): ByteArray? {
        if (request.method != NetworkMethod.POST) return null
        val form = request.form
        val utf8Body = request.utf8Body
        val body = when {
            form != null -> form.entries.joinToString("&") { (key, value) ->
                "${URLEncoder.encode(key, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(value, StandardCharsets.UTF_8.name())}"
            }.encodeToByteArray()
            utf8Body != null -> utf8Body.encodeToByteArray()
            else -> byteArrayOf()
        }
        if (body.size > MAX_BODY_BYTES) throw HostNetworkException(HostNetworkError.BODY_LIMIT)
        return body
    }

    private fun cacheKey(grant: SourceNetworkGrant, request: SourceNetworkRequest, uri: URI): HostNetworkCacheKey? {
        if (request.method == NetworkMethod.POST) return null
        return HostNetworkCacheKey(
            sourceId = grant.sourceId,
            extensionVersion = grant.extensionVersion,
            identity = request.semanticCacheKey ?: "${request.method.name}:${uri}",
            decode = request.decode,
        )
    }

    private inline fun <T> storeBoundedResponse(
        grant: SourceNetworkGrant,
        response: HostTransportResponse,
        custody: ProtectedSourceCookieCustody?,
        acceptedCookieRevision: Long,
        responseCookieRevision: SourceCookieJar.ResponseRevision? = null,
        admitBody: () -> T,
    ): T {
        val url = response.finalUrl
        if (custody == null) {
            cookieJar.store(grant, url, response.headers, responseCookieRevision)
            return admitBody()
        }
        var complete = false
        try {
            return admitBody().also { complete = true }
        } finally {
            custody.storeResponse(url, response.headers, acceptedCookieRevision, complete)
        }
    }

    private fun boundedResponseText(
        response: HostTransportResponse,
        requested: DecodeMode,
        limit: Int,
        readNativeText: Boolean,
        strictDeclaredCharset: Boolean = false,
    ): DecodedText? = when (response) {
        is HostBrowserTextResponse -> {
            response.requireWithin(limit)
            DecodedText(response.text, DecodeMode.UTF8)
        }
        is HostHttpResponse -> {
            if (response.bytes.size > limit) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
            if (!readNativeText) null else {
                val media = response.headers.first("content-type")
                if (strictDeclaredCharset && requested == DecodeMode.AUTO && media != null &&
                    NATIVE_CHARSET_PARAMETER.containsMatchIn(media) && charsetFromContentType(media) == null) {
                    throw HostNetworkException(HostNetworkError.DECODE)
                }
                decode(response.bytes, requested, media).also {
                    // Strict UTF-8 decoding cannot grow its input; legacy charsets can.
                    if (it.mode != DecodeMode.UTF8) requireResponseTextSize(it.text.responseUtf8Size(), limit)
                }
            }
        }
    }

    private fun decode(bytes: ByteArray, requested: DecodeMode, contentType: String?): DecodedText {
        val mode = when (requested) {
            DecodeMode.AUTO -> charsetFromBom(bytes) ?: charsetFromContentType(contentType) ?: DecodeMode.UTF8
            else -> requested
        }
        val charset = when (mode) {
            DecodeMode.UTF8 -> StandardCharsets.UTF_8
            DecodeMode.GB18030 -> runCatching { Charset.forName("GB18030") }
                .getOrElse { throw HostNetworkException(HostNetworkError.DECODE) }
            DecodeMode.BIG5_HKSCS -> runCatching { Charset.forName("Big5-HKSCS") }
                .getOrElse { throw HostNetworkException(HostNetworkError.DECODE) }
            DecodeMode.AUTO -> error("AUTO is resolved before decoding")
        }
        val offset = if (mode == DecodeMode.UTF8 && bytes.startsWith(UTF8_BOM)) UTF8_BOM.size else 0
        val text = try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
                .toString()
        } catch (_: CharacterCodingException) {
            throw HostNetworkException(HostNetworkError.DECODE)
        }
        return DecodedText(text, mode)
    }

    private fun charsetFromBom(bytes: ByteArray): DecodeMode? = if (bytes.startsWith(UTF8_BOM)) DecodeMode.UTF8 else null

    private fun charsetFromContentType(contentType: String?): DecodeMode? = when (
        Regex("charset\\s*=\\s*['\\\"]?([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE).find(contentType.orEmpty())
            ?.groupValues?.get(1)?.lowercase(Locale.ROOT)
    ) {
        "utf-8", "utf8" -> DecodeMode.UTF8
        "gb18030", "gbk", "gb2312" -> DecodeMode.GB18030
        "big5", "big5-hkscs" -> DecodeMode.BIG5_HKSCS
        else -> null
    }

    private data class DecodedText(val text: String, val mode: DecodeMode)

    private companion object {
        const val MAX_BODY_BYTES = 64 * 1024
        const val MAX_REDIRECTS = 5
        val UTF8_BOM = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte())
        val REQUEST_HEADER_ALLOWLIST = setOf("accept", "accept-language", "if-none-match", "if-modified-since")
        val NATIVE_CHARSET_PARAMETER = Regex("(?:^|;)\\s*charset\\s*=", RegexOption.IGNORE_CASE)
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        val EXPOSED_RESPONSE_HEADERS = setOf("content-type", "etag", "last-modified")
    }
}

private class SourceCookieJar {
    private val cookies = ConcurrentHashMap<SourceScope, CookieState>()

    fun requestHeader(grant: SourceNetworkGrant, uri: URI): Map<String, String> =
        requestCookieHeader(grant, uri)?.let { mapOf("cookie" to it) }.orEmpty()

    fun requestCookieHeader(grant: SourceNetworkGrant, uri: URI): String? {
        if (!grant.allowsCookies(uri.asHttpsOrigin())) return null
        val state = cookies[SourceScope(grant.sourceId)] ?: return null
        return synchronized(state) {
            expire(state, System.currentTimeMillis())
            cookieValues(state.entries, uri).takeIf { it.isNotEmpty() }
        }
    }


    fun revision(grant: SourceNetworkGrant): Long {
        val state = cookies.computeIfAbsent(SourceScope(grant.sourceId)) { CookieState() }
        return synchronized(state) { expire(state, System.currentTimeMillis()); state.revision }
    }
    /** Advances only across the exact response store, not an intervening import or other response. */
    class ResponseRevision(var value: Long?)

    fun requireMetadata(grant: SourceNetworkGrant) {
        val state = cookies[SourceScope(grant.sourceId)] ?: return
        synchronized(state) {
            if (state.incompleteOrigins.isNotEmpty()) throw HostCookieMetadataRequiredException()
        }
    }

    fun captureRequestHeaders(grant: SourceNetworkGrant, allowResponseEvolution: Boolean): CapturedCookieHeaders {
        val state = cookies.computeIfAbsent(SourceScope(grant.sourceId)) { CookieState() }
        return synchronized(state) {
            if (state.incompleteOrigins.isNotEmpty()) throw HostCookieMetadataRequiredException()
            expire(state, System.currentTimeMillis())
            val original = state.entries.toList()
            val generation = state.incompleteGeneration
            val evolution = if (allowResponseEvolution) EvolutionCapture(grant, state, original) else null
            // The anchor uses saved inputs, never the mutable live or expected ledger.
            val anchor = if (allowResponseEvolution) digest { field ->
                field("imported-session-v3")
                state.importSeeds.toSortedMap().forEach { (origin, seed) -> field(origin); field(seed) }
                field(state.foreignChain)
            } else ""
            CapturedCookieHeaders(
                lock = state,
                anchor = anchor,
                expected = { uri ->
                    if (!grant.allowsCookies(uri.asHttpsOrigin())) null
                    else cookieValues(evolution?.expected ?: original, uri).takeIf { it.isNotEmpty() }
                },
                current = { uri ->
                    synchronized(state) {
                        // A later complete import cannot revive custody invalidated in between.
                        if (state.incompleteGeneration != generation || state.incompleteOrigins.isNotEmpty()) retired()
                        if (evolution == null) requestCookieHeader(grant, uri)
                        else if (!grant.allowsCookies(uri.asHttpsOrigin())) null
                        // validate() already reconciled this state under the same monitor. A
                        // second expiry clock here could remove a cookie from only one ledger.
                        else cookieValues(state.entries, uri).takeIf { it.isNotEmpty() }
                    }
                },
                validate = { evolution?.validate() },
                revision = { state.revision },
                storeResponse = { uri, headers, revision, complete ->
                    synchronized(state) {
                        if (evolution == null) store(grant, uri, headers)
                        else evolution.storeResponse(uri, headers, revision, complete)
                    }
                },
            )
        }
    }

    class CapturedCookieHeaders(
        val lock: Any,
        val anchor: String,
        val expected: (URI) -> String?,
        val current: (URI) -> String?,
        val validate: () -> Unit,
        val revision: () -> Long,
        val storeResponse: (URI, HostResponseHeaders, Long, Boolean) -> Unit,
    )

    /** All methods execute under CookieState's monitor, also used by custody and ordinary storage. */
    private inner class EvolutionCapture(
        private val grant: SourceNetworkGrant,
        private val state: CookieState,
        original: List<ScopedCookieRecord>,
    ) {
        val expected = original.toMutableList()
        private val lineageGeneration = state.lineageGeneration
        private var expectedRevision = state.revision
        private var invalid = false

        fun validate() {
            if (invalid || state.revision != expectedRevision || state.lineageGeneration != lineageGeneration ||
                state.incompleteOrigins.isNotEmpty() || !reconcile(System.currentTimeMillis())) {
                invalid = true
                retired()
            }
        }

        private fun reconcile(now: Long): Boolean {
            expire(state, now)
            var actualIndex = 0
            val iterator = expected.listIterator()
            while (iterator.hasNext()) {
                val record = iterator.next()
                val actual = state.entries.getOrNull(actualIndex)
                if (actual != null && sameCredential(record, actual)) {
                    // Unchanged semantic revision proves only live expiry/security-neutral metadata
                    // refreshes occurred; copy no identity, scope, value or ordering from the jar.
                    iterator.set(actual)
                    actualIndex++
                } else if (record.isExpired(now)) iterator.remove()
                else return false
            }
            return actualIndex == state.entries.size
        }

        fun storeResponse(uri: URI, headers: HostResponseHeaders, revision: Long, complete: Boolean) {
            val accepted = complete && try {
                validate()
                revision == expectedRevision
            } catch (_: CancellationException) { false }
            val now = System.currentTimeMillis()
            expire(state, now)
            if (accepted) expected.removeAll { it.isExpired(now) }
            if (grant.allowsCookies(uri.asHttpsOrigin())) {
                storeLocked(state, uri, headers, if (accepted) { record, recordTime ->
                    applyRecord(expected, record, recordTime)
                    true
                } else null, now)
            }
            if (!accepted || expected != state.entries) {
                // Ordinary storage already forks each rejected semantic mutation; a no-op adds none.
                // Only an accepted response with an inconsistent poststate needs a defensive fork.
                if (accepted) forkForeign(state, digest { field ->
                    field("rejected-response"); field(uri.toString()); field(state.revision.toString())
                })
                invalid = true
                if (complete) retired()
                return
            }
            expectedRevision = state.revision
        }
    }

    private fun sameCredential(left: ScopedCookieRecord, right: ScopedCookieRecord): Boolean =
        left.identity == right.identity && left.value == right.value && sameSecurity(left, right)

    private fun sameSecurity(left: ScopedCookieRecord, right: ScopedCookieRecord): Boolean =
        left.secure == right.secure && left.httpOnly == right.httpOnly &&
            (left.sameSite ?: "Lax") == (right.sameSite ?: "Lax")

    private fun expire(state: CookieState, now: Long) {
        // Time passing is not a response/import mutation and cannot fork session authority.
        state.entries.removeAll { it.isExpired(now) }
    }

    private fun applyRecord(entries: MutableList<ScopedCookieRecord>, record: ScopedCookieRecord, now: Long) {
        val existing = entries.indexOfFirst { it.identity == record.identity }
        if (record.isExpired(now)) {
            if (existing >= 0) entries.removeAt(existing)
        } else if (existing >= 0) entries[existing] = record
        else entries += record
    }

    private fun digest(block: ((String) -> Unit) -> Unit): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        block { value ->
            val bytes = value.encodeToByteArray()
            try {
                for (shift in 24 downTo 0 step 8) hash.update((bytes.size ushr shift).toByte())
                hash.update(bytes)
            } finally { bytes.fill(0) }
        }
        return hash.digest().toHexString()
    }

    private fun recordDigest(record: ScopedCookieRecord): String = digest { field ->
        field(record.name); field(record.value); field(record.domain); field(record.hostOnly.toString())
        field(record.path); field(record.secure.toString()); field(record.httpOnly.toString())
        field(record.expiresAtMillis?.toString() ?: "session"); field(record.sameSite ?: "unspecified")
    }

    private fun forkForeign(state: CookieState, event: String) {
        state.foreignChain = digest { field -> field(state.foreignChain); field(event) }
        state.lineageGeneration++
    }

    private fun retired(): Nothing = throw CancellationException("Native cookie authority retired")

    private fun cookieValues(entries: List<ScopedCookieRecord>, uri: URI): String {
        val host = uri.host.lowercase(Locale.ROOT)
        val path = uri.path.ifBlank { "/" }
        return buildString {
            entries.forEach { stored ->
                if (stored.matches(host, path)) {
                    if (isNotEmpty()) append("; ")
                    append(stored.name).append('=').append(stored.value)
                }
            }
        }
    }

    fun seed(grant: SourceNetworkGrant, origin: URI, rawCookie: String, metadata: ScopedCookieMetadata?, legacy: Boolean) {
        require(grant.allowsCookies(origin.asHttpsOrigin())) { "Cookie origin is not granted" }
        val state = cookies.computeIfAbsent(SourceScope(grant.sourceId)) { CookieState() }
        val host = origin.host.lowercase(Locale.ROOT)
        synchronized(state) {
            // Preserve every captured input, including already-expired records, before filtering.
            val canonicalOrigin = origin.asHttpsOrigin().canonical
            val seed = digest { field ->
                field("import-v3"); field(rawCookie); field(if (metadata == null) "incomplete" else "complete")
                metadata?.records?.forEach { field(recordDigest(it)) }
            }
            if (state.importSeeds.put(canonicalOrigin, seed) != null) {
                forkForeign(state, digest { field -> field("reimport"); field(canonicalOrigin); field(seed) })
            } else state.lineageGeneration++
            state.revision++
            expire(state, System.currentTimeMillis())
            if (metadata != null) {
                val now = System.currentTimeMillis()
                val live = state.entries.filterNot { it.isExpired(now) }
                val incoming = metadata.records.filterNot { it.isExpired(now) }
                val incomingIdentities = incoming.mapTo(HashSet(incoming.size)) { it.identity }
                val merged = live.filterTo(ArrayList(live.size + incoming.size)) {
                    !it.matches(host, "/") || it.identity in incomingIdentities
                }
                // Keep known identities in place. New records precede their next known anchor,
                // so importing another origin cannot move an intervening host-only occurrence.
                var nextAnchor = merged.size
                for (index in incoming.indices.reversed()) {
                    val record = incoming[index]
                    val existing = merged.indexOfFirst { it.identity == record.identity }
                    if (existing >= 0) {
                        merged[existing] = record
                        nextAnchor = existing
                    } else merged.add(nextAnchor, record)
                }
                // Compare scope identities, not historical values: a legitimate shared-value or
                // expiry refresh updates in place, while existing custody checks effective values.
                if (!sameRootOrder(incoming, merged, host) || state.capturedRootHosts.any {
                        it != host && !sameRootOrder(live, merged, it)
                    }) {
                    state.incompleteOrigins += origin.asHttpsOrigin().canonical
                    state.incompleteGeneration++
                    return@synchronized
                }
                state.entries.clear()
                state.entries.addAll(merged)
                state.capturedRootHosts += host
                state.incompleteOrigins.remove(origin.asHttpsOrigin().canonical)
            } else {
                state.incompleteOrigins += origin.asHttpsOrigin().canonical
                state.incompleteGeneration++
                // Malformed supplied scope is not a historical header-only session.
                // Keep previously valid records, but never replay unvalidated cookie guesses.
                if (!legacy) return@synchronized
                // Historical request-header imports retain ordinary-read compatibility only.
                rawCookie.split(';').map(String::trim).filter(String::isNotEmpty).forEach { pair ->
                    val separator = pair.indexOf('=')
                    if (separator <= 0) return@forEach
                    val name = pair.substring(0, separator).trim()
                    val value = pair.substring(separator + 1).trim()
                    if (!COOKIE_NAME.matches(name) || '\u0000' in value) return@forEach
                    val stored = ScopedCookieRecord(name, value, host, hostOnly = true, path = "/")
                    val existing = state.entries.indexOfFirst { it.identity == stored.identity }
                    if (existing >= 0) state.entries[existing] = stored else state.entries += stored
                }
            }
        }
    }

    private fun sameRootOrder(expected: List<ScopedCookieRecord>, actual: List<ScopedCookieRecord>, host: String): Boolean {
        var actualIndex = 0
        for (record in expected) {
            if (!record.matches(host, "/")) continue
            while (actualIndex < actual.size && !actual[actualIndex].matches(host, "/")) actualIndex++
            if (actualIndex == actual.size || actual[actualIndex].identity != record.identity) return false
            actualIndex++
        }
        while (actualIndex < actual.size) {
            if (actual[actualIndex].matches(host, "/")) return false
            actualIndex++
        }
        return true
    }

    fun store(grant: SourceNetworkGrant, requestUri: URI, headers: HostResponseHeaders,
        responseRevision: ResponseRevision? = null) {
        if (!grant.allowsCookies(requestUri.asHttpsOrigin())) return
        val state = cookies.computeIfAbsent(SourceScope(grant.sourceId)) { CookieState() }
        synchronized(state) {
            val unchanged = responseRevision?.value == state.revision
            storeLocked(state, requestUri, headers)
            if (responseRevision != null) responseRevision.value = if (unchanged) state.revision else null
        }
    }

    private fun storeLocked(state: CookieState, requestUri: URI, headers: HostResponseHeaders,
        admitRecord: ((ScopedCookieRecord, Long) -> Boolean)? = null,
        now: Long = System.currentTimeMillis()) {
        expire(state, now)
        headers.forEachValue("set-cookie") { rawHeader ->
            val parsed = runCatching { HttpCookie.parse(rawHeader) }.getOrDefault(emptyList())
            val declaredMaxAge = if (parsed.size == 1) rawMaxAge(rawHeader) else -1L
            val rawPair = rawHeader.substringBefore(';')
            val pairSeparator = rawPair.indexOf('=')
            parsed.forEach { cookie ->
                val domain = cookie.domain?.trimStart('.')?.lowercase(Locale.ROOT).orEmpty()
                val requestHost = requestUri.host.lowercase(Locale.ROOT)
                if (domain.isEmpty() || requestHost == domain || requestHost.endsWith(".$domain")) {
                    val maxAge = if (declaredMaxAge >= 0) declaredMaxAge else cookie.maxAge
                    val expires = when {
                        maxAge < 0 && !cookie.hasExpired() -> null
                        maxAge <= 0 -> now
                        maxAge > (Long.MAX_VALUE - now) / 1000 -> Long.MAX_VALUE
                        else -> now + maxAge * 1000
                    }
                    val stored = ScopedCookieRecord(
                        name = cookie.name,
                        value = if (parsed.size == 1 && pairSeparator > 0 && rawPair.substring(0, pairSeparator).trim() == cookie.name)
                            rawPair.substring(pairSeparator + 1).trim() else cookie.value,
                        domain = domain.ifEmpty { requestHost },
                        hostOnly = domain.isEmpty(),
                        path = cookie.path?.takeIf { it.startsWith('/') } ?: defaultPath(requestUri),
                        secure = cookie.secure,
                        httpOnly = cookie.isHttpOnly,
                        expiresAtMillis = expires,
                        sameSite = SAME_SITE.find(rawHeader)?.groupValues?.get(1)?.let { value ->
                            when (value.lowercase(Locale.ROOT)) {
                                "none" -> "None"
                                "strict" -> "Strict"
                                else -> "Lax"
                            }
                        },
                    )
                    val existing = state.entries.indexOfFirst { it.identity == stored.identity }
                    // An ordinary response with no effective storage change cannot retire work.
                    if (existing < 0 && stored.isExpired(now) || existing >= 0 && state.entries[existing] == stored)
                        return@forEach
                    // Only a live, same-effective metadata refresh is semantically neutral.
                    val metadataRefresh = existing >= 0 && !stored.isExpired(now) &&
                        !state.entries[existing].isExpired(now) && sameCredential(state.entries[existing], stored)
                    val trusted = admitRecord?.invoke(stored, now) == true
                    applyRecord(state.entries, stored, now)
                    // Count each ordered semantic write, including a change later reverted.
                    if (!metadataRefresh) {
                        state.revision++
                        if (!trusted) forkForeign(state, digest { field ->
                            field("response"); field(requestUri.toString()); field(recordDigest(stored))
                        })
                    }
                    // A native response never completes historical imported metadata.
                }
            }
        }
    }

    // HttpCookie still owns header admission; recover only unquoted RFC Max-Age attributes.
    // Last supported declaration wins; -1 is absent/unsupported, while explicit negatives become 0.
    private fun rawMaxAge(rawHeader: String): Long {
        var result = -1L
        var separator = rawHeader.indexOf(';')
        while (separator >= 0) {
            var start = separator + 1
            separator = rawHeader.indexOf(';', start)
            val end = if (separator < 0) rawHeader.length else separator
            while (start < end && (rawHeader[start] == ' ' || rawHeader[start] == '\t')) start++
            if (end - start < 7 || !rawHeader.regionMatches(start, "Max-Age", 0, 7, ignoreCase = true)) continue
            start += 7
            while (start < end && (rawHeader[start] == ' ' || rawHeader[start] == '\t')) start++
            if (start == end || rawHeader[start] != '=') continue
            start++
            while (start < end && (rawHeader[start] == ' ' || rawHeader[start] == '\t')) start++
            var valueEnd = end
            while (valueEnd > start && (rawHeader[valueEnd - 1] == ' ' || rawHeader[valueEnd - 1] == '\t')) valueEnd--
            val negative = start < valueEnd && rawHeader[start] == '-'
            if (negative) start++
            if (start == valueEnd) continue
            var seconds = 0L
            var valid = true
            while (start < valueEnd) {
                val digit = rawHeader[start++] - '0'
                if (digit !in 0..9 || !negative && seconds > (Long.MAX_VALUE - digit) / 10) {
                    valid = false
                    break
                }
                if (!negative) seconds = seconds * 10 + digit
            }
            if (valid) result = if (negative) 0L else seconds
        }
        return result
    }

    private fun defaultPath(uri: URI): String {
        val requestPath = uri.path.takeIf { it.startsWith('/') && it.isNotEmpty() } ?: return "/"
        val rightmostSlash = requestPath.lastIndexOf('/')
        return if (rightmostSlash == 0) "/" else requestPath.substring(0, rightmostSlash)
    }

    private data class SourceScope(val sourceId: String)
    private class CookieState {
        val entries = mutableListOf<ScopedCookieRecord>()
        val importSeeds = mutableMapOf<String, String>()
        var foreignChain = ""
        var lineageGeneration = 0L
        var revision = 0L
        val incompleteOrigins = mutableSetOf<String>()
        val capturedRootHosts = mutableSetOf<String>()
        var incompleteGeneration = 0L
    }

    private companion object {
        val SAME_SITE = Regex("(?:^|;)\\s*SameSite\\s*=\\s*(None|Lax|Strict)(?=\\s*(?:;|$))", RegexOption.IGNORE_CASE)
        val COOKIE_NAME = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}$")
    }
}

private fun URI.asHttpsOrigin(): HttpsOrigin = HttpsOrigin(
    "https://${host}${if (port in 1..65535 && port != 443) ":$port" else ""}",
)

private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
