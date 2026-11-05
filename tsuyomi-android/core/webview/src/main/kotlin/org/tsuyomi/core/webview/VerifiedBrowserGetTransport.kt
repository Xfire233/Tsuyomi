/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.webview

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.net.URI
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import kotlin.coroutines.resume

/**
 * Host-owned GET retry after a user-completed verified session. Direct HttpURLConnection remains
 * first; this transport only runs when classified Home/Search/Detail/Directory/Chapter/shelf reads
 * still see a challenge. HTML never leaves the host, and HXP code never receives the WebView.
 */
class VerifiedBrowserGetTransport(
    context: Context,
    private val sourceId: String,
    private val allowedOrigins: Set<HttpsOrigin>,
) : HostHttpTransport {
    private val appContext = context.applicationContext
    private val credentials = SourceCredentialStore(appContext)
    private var nextRequestAt = 0L
    private var pacingMillis = MIN_INTERVAL_MS
    private var lastFetchAt = 0L
    private var burst = 0
    private var pendingCapture: CancellableContinuation<String>? = null


    override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
        if (request.method != NetworkMethod.GET || request.body != null) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        val origin = originOf(request.url) ?: throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
        if (allowedOrigins.none { it.canonical == origin.canonical }) {
            throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
        }
        pace()
        val response = ControlledWebLoginSession.withIdleBrowser {
            withContext(Dispatchers.Main) { fetch(request, origin) }
        } ?: throw HostNetworkException(HostNetworkError.TRANSPORT)
        return response
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetch(request: HostHttpRequest, origin: HttpsOrigin): HostHttpResponse {
        var ownedView: WebView? = null
        var failure: Throwable? = null
        try {
            val sessions = restoreSessions(origin)
            val userAgent = sessions.firstOrNull { it.first.canonical == origin.canonical }?.second?.userAgent
                ?: sessions.firstOrNull()?.second?.userAgent
            restoreCookies(sessions)
            val view = WebView(appContext)
            ownedView = view
            view.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 1080, 1920)
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = true
                setSupportMultipleWindows(false)
                if (userAgent != null) userAgentString = userAgent
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
            val finished = Channel<Unit>(Channel.CONFLATED)
            view.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (ownedView !== view) return true
                    val error = HostNetworkException(HostNetworkError.TRANSPORT)
                    ownedView = null
                    try {
                        try {
                            (view.parent as? ViewGroup)?.removeView(view)
                        } finally {
                            // Do not send stop/load/cache calls to an unusable renderer.
                            view.destroy()
                        }
                    } finally {
                        finished.close(error)
                        pendingCapture?.let { continuation ->
                            pendingCapture = null
                            if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                        }
                    }
                    return true
                }

                override fun shouldOverrideUrlLoading(view: WebView, webRequest: WebResourceRequest): Boolean {
                    if (ownedView !== view) return true
                    return originOf(URI(webRequest.url.toString()))?.canonical !in allowedOrigins.map { it.canonical }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (ownedView === view) finished.trySend(Unit)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    if (ownedView === view) finished.trySend(Unit)
                }
            }
            val extraHeaders = request.referrer?.let { mapOf("Referer" to it.toASCIIString()) }.orEmpty()
            if (extraHeaders.isEmpty()) view.loadUrl(request.url.toString()) else view.loadUrl(request.url.toString(), extraHeaders)
            val isCurrent = { ownedView === view }
            awaitSettled(finished, view, request.timeoutMs, isCurrent)
            if (ownedView !== view) throw HostNetworkException(HostNetworkError.TRANSPORT)
            val html = captureHtml(view, request.maxResponseBytes)
            if (ownedView !== view) throw HostNetworkException(HostNetworkError.TRANSPORT)
            if (pageMarkersOf(html).contains(ACCESS_DENIED_MARKER)) {
                noteBlocked()
                throw HostNetworkException(HostNetworkError.TRANSPORT)
            }
            noteServed()
            persistCookies(sessions, view.settings.userAgentString.orEmpty(), isCurrent)
            if (ownedView !== view) throw HostNetworkException(HostNetworkError.TRANSPORT)
            val bytes = encode(html, request.decode)
            if (bytes.size > request.maxResponseBytes) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
            return HostHttpResponse(
                status = 200,
                finalUrl = request.url,
                headers = HostResponseHeaders.of("content-type" to "text/html; charset=${charsetName(request.decode)}"),
                bytes = bytes,
            )
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    try {
                        val view = ownedView
                        ownedView = null
                        view?.let(::releaseView)
                    } finally {
                        clearBrowserCookies()
                    }
                }
            } catch (cleanupFailure: Throwable) {
                if (failure == null) throw cleanupFailure
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            }
        }
    }

    /**
     * The site sits behind a WAF that rejects a sustained burst of browser requests, but one page
     * load legitimately needs several fetches in a row. Throttle only once a burst exceeds the
     * allowed number, so interactive reading stays responsive and a fan-out still backs off.
     */
    private suspend fun pace() {
        val now = SystemClock.uptimeMillis()
        burst = if (now - lastFetchAt <= BURST_WINDOW_MS) burst + 1 else 1
        if (burst > BURST_FREE_FETCHES) {
            val wait = nextRequestAt - now
            if (wait > 0) delay(wait)
        }
        lastFetchAt = SystemClock.uptimeMillis()
        nextRequestAt = lastFetchAt + pacingMillis
    }

    private fun noteBlocked() {
        pacingMillis = (pacingMillis * 2).coerceAtMost(MAX_INTERVAL_MS)
        Log.w(WEBVIEW_TIMING_TAG, "blocked-backoff interval=${pacingMillis}ms")
    }

    private fun noteServed() {
        pacingMillis = (pacingMillis * 3 / 4).coerceAtLeast(MIN_INTERVAL_MS)
    }

    private fun releaseView(view: WebView) {
        try {
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
        } finally {
            view.destroy()
        }
    }


    private fun pageMarkersOf(html: String): String = buildList {
        if (html.contains("Just a moment", ignoreCase = true)) add("just-a-moment")
        if (html.contains("challenge-platform")) add("challenge-platform")
        if (html.contains("cf_chl_opt")) add("cf-chl-opt")
        if (html.contains("Access denied", ignoreCase = true) || html.contains("restricted access", ignoreCase = true)) {
            add(ACCESS_DENIED_MARKER)
        }
        if (html.contains("登录")) add("login-zh")
        if (html.contains("password", ignoreCase = true)) add("password")
    }.joinToString(",")

    private fun restoreSessions(initial: HttpsOrigin): List<Pair<HttpsOrigin, VerifiedBrowserSession>> {
        val store = VerifiedBrowserSessionStore(credentials)
        val initialSession = store.getSnapshot(SourceCredentialPartition(sourceId, initial))?.session
            ?: throw HostNetworkException(HostNetworkError.TRANSPORT)
        return buildList {
            add(initial to initialSession)
            allowedOrigins.forEach { origin ->
                if (origin.canonical == initial.canonical) return@forEach
                store.getSnapshot(SourceCredentialPartition(sourceId, origin))
                    ?.session
                    ?.takeIf { it.userAgent == initialSession.userAgent }
                    ?.let { add(origin to it) }
            }
        }
    }

    private suspend fun restoreCookies(sessions: List<Pair<HttpsOrigin, VerifiedBrowserSession>>) {
        val cookies = CookieManager.getInstance()
        // Do not mix scoped records with an earlier source's or legacy replay's global jar.
        clearBrowserCookies()
        sessions.forEach { (origin, session) ->
            session.restoreCookieHeaders(origin).forEach { header ->
                suspendCancellableCoroutine { continuation ->
                    cookies.setCookie("${origin.canonical}/", header) { accepted ->
                        if (continuation.isActive) {
                            if (accepted) continuation.resume(Unit)
                            else continuation.resumeWith(Result.failure(
                                CookieMetadataCompletionException(CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE),
                            ))
                        }
                    }
                }
            }
        }
        cookies.flush()
    }

    private suspend fun persistCookies(
        sessions: List<Pair<HttpsOrigin, VerifiedBrowserSession>>,
        userAgent: String,
        isCurrent: () -> Boolean,
    ) {
        val completion = currentCoroutineContext()
        credentials.withExclusiveAccess {
            completion.ensureActive()
            if (!isCurrent()) throw HostNetworkException(HostNetworkError.TRANSPORT)
            val store = VerifiedBrowserSessionStore(credentials)
            // Any historical replay taints the shared jar, including overlapping sibling origins.
            val includeMetadata = sessions.all { it.second.cookieInfo != null } &&
                ControlledWebLoginSession.isCookieMetadataSupported()
            val candidates = try {
                sessions.mapNotNull { (origin, session) ->
                    val partition = SourceCredentialPartition(sourceId, origin)
                    if (store.getSnapshot(partition)?.session != session) return@mapNotNull null
                    if (session.cookieInfo != null && !includeMetadata) return@mapNotNull null
                    val captured = captureBrowserCookies(origin, userAgent.ifBlank { session.userAgent }, includeMetadata)
                        ?: return@mapNotNull null
                    if (captured == session) null else partition to captured
                }
            } catch (_: CookieMetadataCompletionException) {
                // A read cannot silently complete legacy custody or discard prior full metadata.
                return@withExclusiveAccess
            }
            candidates.forEach { (partition, session) ->
                completion.ensureActive()
                store.put(partition, session)
            }
        }
    }

    private suspend fun awaitSettled(
        finished: Channel<Unit>,
        view: WebView,
        timeoutMs: Int,
        isCurrent: () -> Boolean,
    ) {
        val budget = timeoutMs.coerceIn(3_000, 25_000).toLong()
        // A challenge interstitial reloads itself when it is solved, and a page reports finished
        // before late scripts mutate the DOM. Keep consuming finish signals inside one bounded
        // budget instead of polling, and never hand a solved-away challenge back to the caller.
        withTimeoutOrNull(budget) {
            while (true) {
                finished.receive()
                delay(SETTLE_MS)
                if (!isCurrent()) throw HostNetworkException(HostNetworkError.TRANSPORT)
                if (!view.title.orEmpty().contains("Just a moment", ignoreCase = true)) return@withTimeoutOrNull
            }
        }
    }

    private suspend fun captureHtml(view: WebView, maxBytes: Int): String {
        val rawResult = try {
            suspendCancellableCoroutine<String> { continuation ->
                pendingCapture = continuation
                view.evaluateJavascript(
                    """(function(){var root=document.documentElement;var html=root?root.outerHTML:'';return JSON.stringify({html:html.length<=$maxBytes?html:null,oversized:html.length>$maxBytes});})()""",
                ) { value -> if (continuation.isActive) continuation.resume(value) }
            }
        } finally {
            pendingCapture = null
        }
        val payload = when (val value = JSONTokener(rawResult).nextValue()) {
            is JSONObject -> value
            is String -> JSONObject(value)
            else -> throw HostNetworkException(HostNetworkError.TRANSPORT)
        }
        if (payload.getBoolean("oversized")) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
        val html = payload.optString("html")
        if (html.isBlank()) throw HostNetworkException(HostNetworkError.TRANSPORT)
        return html
    }

    private fun encode(html: String, decode: DecodeMode): ByteArray {
        val charset = when (decode) {
            DecodeMode.AUTO, DecodeMode.UTF8 -> StandardCharsets.UTF_8
            DecodeMode.GB18030 -> Charset.forName("GB18030")
            DecodeMode.BIG5_HKSCS -> Charset.forName("Big5-HKSCS")
        }
        return html.toByteArray(charset)
    }

    private fun charsetName(decode: DecodeMode): String = when (decode) {
        DecodeMode.AUTO, DecodeMode.UTF8 -> "utf-8"
        DecodeMode.GB18030 -> "gb18030"
        DecodeMode.BIG5_HKSCS -> "big5-hkscs"
    }

    private fun originOf(uri: URI): HttpsOrigin? {
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.userInfo != null) {
            return null
        }
        return runCatching {
            HttpsOrigin("https://${uri.host}${if (uri.port in 1..65535 && uri.port != 443) ":${uri.port}" else ""}")
        }.getOrNull()
    }

    private companion object {
        /** Bounded settle after onPageFinished so late DOM mutations are still captured. */
        const val SETTLE_MS = 250L

        /** Sustained fetches inside this window count as one burst. */
        const val BURST_WINDOW_MS = 5_000L

        /** Fetches a single page load may make before throttling starts. */
        const val BURST_FREE_FETCHES = 3

        /** Minimum interval between verified fetches; the WAF rejected a 1.2s cadence after four pages. */
        const val MIN_INTERVAL_MS = 2_000L

        /** Upper bound of the exponential backoff applied after a WAF rejection. */
        const val MAX_INTERVAL_MS = 15_000L

        const val ACCESS_DENIED_MARKER = "access-denied"

        /** Diagnostic timing tag: one line per verified fallback fetch. */
        const val WEBVIEW_TIMING_TAG = "TsuyomiWebView"
    }
}
