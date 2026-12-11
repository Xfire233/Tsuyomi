/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.net.URI
import java.net.URLDecoder
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceNetworkRequest

/** A null segment reserves the entire single-segment host-binding family. */
class ProtectedSourceSurface(val origin: HttpsOrigin, segments: List<String?>) {
    val segments: List<String?> = java.util.Collections.unmodifiableList(segments.toList())

    fun matches(uri: URI): Boolean {
        if (!uri.scheme.equals("https", true) || uri.host == null) return false
        val actualOrigin = HttpsOrigin("https://${uri.host}${if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"}")
        if (actualOrigin.canonical != origin.canonical) return false
        val actual = canonicalProtectedSegments(uri)
        return actual.size == segments.size && actual.zip(segments).all { (value, expected) -> expected == null || value == expected }
    }
}

/** Identity-owned native rule. Membership in the active grant uses object identity, not producer data. */
class ProtectedSourceReadRule(
    val operation: String,
    val initial: ProtectedSourceSurface,
    val redirects: List<ProtectedSourceSurface>,
    val referrer: ProtectedSourceSurface?,
    val accept: String? = null,
    /** Never follow a redirect; return it with its single same-origin Location as observed evidence. */
    val observeRedirect: Boolean = false,
    val method: NetworkMethod = NetworkMethod.GET,
    val contentType: String? = null,
) {
    init {
        require(method == NetworkMethod.GET || method == NetworkMethod.POST)
        require(contentType == null || method == NetworkMethod.POST)
        require(!observeRedirect || redirects.isEmpty())
    }
}

/** Exact expanded semantic reads minted by the native policy interpreter, never by JavaScript. */
class ProtectedSourceRequestContext(
    val rule: ProtectedSourceReadRule,
    val request: SourceNetworkRequest,
    val redirects: List<String>,
) {
    init {
        require(request.method == rule.method)
        require(request.method == NetworkMethod.POST || request.form == null && request.utf8Body == null)
        require(rule.accept == null || rule.accept in setOf("application/json", "text/html", "text/plain", "text/html,application/xhtml+xml"))
        require(request.headers == buildMap {
            rule.accept?.let { put("Accept", it) }
            rule.contentType?.let { put("Content-Type", it) }
        })
        require(request.cache == NetworkCacheMode.NETWORK_ONLY && request.semanticCacheKey == null)
        require(rule.initial.matches(URI(request.url)))
        require(redirects.size == rule.redirects.size && redirects.size <= 5)
        redirects.zip(rule.redirects).forEach { (url, surface) -> require(surface.matches(URI(url))) }
        require((request.referrerUrl == null) == (rule.referrer == null))
        request.referrerUrl?.let { require(requireNotNull(rule.referrer).matches(URI(it))) }
    }

    internal fun validate(actual: SourceNetworkRequest) {
        if (actual != request) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
    }
}

/** Host-only header proof; it grants no request to a protected destination. */
class ProtectedSourceMediaReferrer internal constructor(
    internal val gateway: HostNetworkGateway,
    internal val grant: SourceNetworkGrant,
    internal val context: ProtectedSourceRequestContext,
) {
    override fun toString(): String = "ProtectedSourceMediaReferrer(redacted)"
}

/** Reject path aliases before matching, including encoded separators and double-decoding. */
internal fun canonicalProtectedSegments(uri: URI): List<String> {
    fun invalid(): Nothing = throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
    if (uri.userInfo != null || uri.fragment != null || uri.rawPath.contains('\\')) invalid()
    val raw = uri.rawPath.orEmpty()
    if (raw.isEmpty() || raw == "/") return emptyList()
    if (!raw.startsWith('/')) invalid()
    return raw.substring(1).split('/').map { segment ->
        if (segment.isEmpty() || '+' in segment) invalid()
        val decoded = try { URLDecoder.decode(segment, "UTF-8") } catch (_: IllegalArgumentException) { invalid() }
        if (decoded in setOf(".", "..") || decoded.any { it == '/' || it == '\\' || it == '%' || it == '?' || it == '#' || it.code < 32 || it.code == 127 } || '\uFFFD' in decoded) invalid()
        decoded
    }
}
