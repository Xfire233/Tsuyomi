/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.HttpsOrigin

/** Signed mutation boundary; the trusted builder owns website path and form semantics. */
class ProtectedSourceMutationRule(val origin: HttpsOrigin, val method: NetworkMethod) {
    init { require(method == NetworkMethod.GET || method == NetworkMethod.POST) }
}

/** Identity-owned stage grant, constructed only from the verified native policy. No ordinary bypass. */
class ProtectedSourceNativeRule(
    val initial: ProtectedSourceSurface,
    val method: NetworkMethod,
    val referrer: ProtectedSourceSurface?,
    redirects: List<ProtectedSourceSurface>,
    headerNames: Set<String>,
    val mutation: Boolean,
    val maxResponseBytes: Int? = null,
) {
    val redirects = redirects.toList()
    val headerNames = headerNames.map { it.lowercase(java.util.Locale.ROOT) }.toSet()
    init {
        require(method == NetworkMethod.GET || method == NetworkMethod.POST)
        require(!mutation || redirects.isEmpty())
        require(this.headerNames.none { it in FORBIDDEN || it.startsWith("sec-") || it.startsWith("proxy-") })
        require(maxResponseBytes == null || maxResponseBytes in 1..131075)
    }
    private companion object {
        val FORBIDDEN = setOf("cookie", "set-cookie", "host", "origin", "referer", "user-agent", "content-length", "content-type", "connection", "keep-alive", "transfer-encoding", "te", "trailer", "upgrade", "proxy-authenticate", "proxy-authorization")
    }
}

/** Native operation proof. Cookie values and watched URLs never leave this private custody owner. */
class ProtectedSourceCookieCustody internal constructor(
    private val owner: Any,
    private val grant: SourceNetworkGrant,
    /** Host-only keyed authority; never a site UID or a JavaScript/UI/export value. */
    val authority: String,
    private val expectedHeader: (java.net.URI) -> String?,
    private val currentHeader: (java.net.URI) -> String?,
    private val deriveAuthority: (String, java.net.URI) -> String,
    private val stateLock: Any,
    private val validateState: () -> Unit,
    private val currentRevision: () -> Long,
    private val allowPreparedRequestExpiry: Boolean,
    private val responseStore: (java.net.URI, HostResponseHeaders, Long, Boolean) -> Unit,
) {
    private val watched = linkedSetOf<java.net.URI>()
    private var retired = false

    /** Transport/framing failures retire work without replacing the original typed failure. */
    internal fun invalidate() = synchronized(stateLock) { retired = true }

    internal fun requireOwner(expectedOwner: Any, expectedGrant: SourceNetworkGrant) = synchronized(stateLock) {
        if (owner !== expectedOwner || grant !== expectedGrant) retire()
    }

    private fun watch(uri: java.net.URI): java.net.URI {
        // Query/cursor changes cannot affect cookie scope; retain one check per origin/path.
        val scope = java.net.URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null)
        watched += scope
        return scope
    }

    internal fun watchRequest(uri: java.net.URI) = synchronized(stateLock) {
        watch(uri)
        admit()
    }

    /** Validates and freezes the exact outgoing header under the same custody/jar lock. */
    internal fun prepareRequest(uri: java.net.URI): PreparedRequest = synchronized(stateLock) {
        val scope = watch(uri)
        admit()
        PreparedRequest(scope, expectedHeader(scope), currentRevision())
    }

    /** Host-only proof retained with the serialized request, never recaptured at physical handoff. */
    internal inner class PreparedRequest internal constructor(
        private val scope: java.net.URI,
        private val cookieHeader: String?,
        private val preparedRevision: Long,
    ) {
        val headers: Map<String, String> = cookieHeader?.let { mapOf("cookie" to it) }.orEmpty()

        fun accept(): Long = synchronized(stateLock) {
            // v3 validates the original ledger with one reconciled expiry instant. It must not
            // compare the frozen serialized header to the ledger after that natural expiry.
            admit()
            if (allowPreparedRequestExpiry) {
                if (currentRevision() != preparedRevision) retire()
            } else if (cookieHeader != expectedHeader(scope)) {
                // Strict v1 keeps its exact-header acceptance check and scope semantics.
                retire()
            }
            currentRevision()
        }
    }

    /** Storage must still run when protected admission fails; the jar owns that atomic decision. */
    internal fun storeResponse(uri: java.net.URI, headers: HostResponseHeaders, revision: Long,
        complete: Boolean = true) = synchronized(stateLock) {
        try {
            responseStore(uri, headers, if (retired) -1L else revision, complete)
            if (!complete) {
                retired = true
                return@synchronized
            }
            admit()
        } catch (error: java.util.concurrent.CancellationException) {
            retired = true
            throw error
        }
    }

    /** Rechecks all executed stages, including after parser or durable acceptance suspensions. */
    fun admit() = synchronized(stateLock) {
        if (retired) retire()
        try {
            validateState()
            if (watched.any { currentHeader(it) != expectedHeader(it) }) retire()
        } catch (error: java.util.concurrent.CancellationException) {
            retired = true
            throw error
        }
    }

    /** Derive another exact native read scope from THIS original snapshot, never the live jar. */
    fun authorityFor(operation: String, identityUrl: String): String = synchronized(stateLock) {
        admit()
        val uri = try { java.net.URI(identityUrl) }
            catch (_: java.net.URISyntaxException) { throw HostNetworkException(HostNetworkError.INVALID_REQUEST) }
        val value = deriveAuthority(operation, uri)
        watchRequest(uri)
        value
    }

    private fun retire(): Nothing {
        retired = true
        throw java.util.concurrent.CancellationException("Native cookie authority retired")
    }

    override fun toString(): String = "ProtectedSourceCookieCustody(redacted)"
}

/** Only this short-lived lane handle can invoke native stages. Retaining it cannot retain authority. */
class ProtectedSourceTransaction internal constructor(
    private val execute: suspend (ProtectedSourceNativeRule, String, Map<String, String>, ByteArray?, String?, DecodeMode, String?, List<String>, suspend () -> Unit) -> org.tsuyomi.shared.sourcecontract.SourceNetworkResponse,
) {
    @Volatile private var active = true
    private val requestLock = kotlinx.coroutines.sync.Mutex()
    internal fun retire() { active = false }
    suspend fun request(rule: ProtectedSourceNativeRule, url: String, headers: Map<String, String>, body: ByteArray?,
        contentType: String?, decode: DecodeMode, referrer: String?, redirects: List<String>,
        acceptance: suspend () -> Unit = {}): org.tsuyomi.shared.sourcecontract.SourceNetworkResponse {
        // One physical stage at a time even if a host caller mistakenly launches concurrent children.
        requestLock.lock()
        try {
            check(active)
            return execute(rule, url, headers, body, contentType, decode, referrer, redirects, acceptance)
        } finally { requestLock.unlock() }
    }
}
