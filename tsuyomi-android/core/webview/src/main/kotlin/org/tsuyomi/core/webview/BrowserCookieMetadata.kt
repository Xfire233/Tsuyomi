/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.webview

import android.webkit.CookieManager
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import org.tsuyomi.core.network.ScopedCookieMetadata
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.shared.sourcecontract.HttpsOrigin

enum class CookieMetadataCompletionFailure {
    UNSUPPORTED_PROVIDER,
    INCOMPLETE_CAPTURE,
}

class CookieMetadataCompletionException(val reason: CookieMetadataCompletionFailure) :
    IllegalStateException(
        when (reason) {
            CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER -> "The WebView provider cannot capture cookie metadata"
            CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE -> "The browser cookie metadata capture is incomplete"
        },
    )

internal fun cookieMetadataSupported(): Boolean =
    WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)

/** One bounded read at the already admitted origin root; never discovers additional cookie paths. */
internal fun captureBrowserCookies(
    origin: HttpsOrigin,
    userAgent: String,
    includeMetadata: Boolean,
): VerifiedBrowserSession? {
    val cookies = CookieManager.getInstance()
    val root = "${origin.canonical}/"
    val before = cookies.getCookie(root)?.takeIf(String::isNotBlank)
    val info = if (includeMetadata) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
            try {
                CookieManagerCompat.getCookieInfo(cookies, root)
            } catch (_: UnsupportedOperationException) {
                throw CookieMetadataCompletionException(CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER)
            }
        } else {
            throw CookieMetadataCompletionException(CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER)
        }
    } else null
    val after = cookies.getCookie(root)?.takeIf(String::isNotBlank)
    if (before != after || (before == null && !info.isNullOrEmpty())) incompleteCookieCapture()
    if (before == null) return null
    val session = try {
        VerifiedBrowserSession(before, userAgent, info)
    } catch (_: IllegalArgumentException) {
        incompleteCookieCapture()
    }
    if (info != null && ScopedCookieMetadata.parse(origin, before, info) == null) incompleteCookieCapture()
    return session
}

internal fun VerifiedBrowserSession.restoreCookieHeaders(origin: HttpsOrigin): List<String> {
    val info = cookieInfo
    if (info != null) {
        return ScopedCookieMetadata.parse(origin, requestCookies, info)?.restoreHeaders
            ?: incompleteCookieCapture()
    }
    // Historical request headers cannot prove scope. Callers must retain incomplete custody.
    return requestCookies.split(';').mapNotNull { fragment ->
        fragment.trim().takeIf { it.indexOf('=') > 0 }?.let { "$it; Path=/; Secure" }
    }
}

internal fun incompleteCookieCapture(): Nothing =
    throw CookieMetadataCompletionException(CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE)

internal suspend fun clearBrowserCookies() {
    val cookies = CookieManager.getInstance()
    suspendCancellableCoroutine { continuation ->
        cookies.removeAllCookies { if (continuation.isActive) continuation.resume(Unit) }
    }
    cookies.flush()
}
