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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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

internal fun isActiveMainFrameError(view: WebView, activeWebView: WebView?, request: WebResourceRequest?): Boolean =
    view === activeWebView && request?.isForMainFrame == true

internal fun settledAllowedUrl(url: String?, fallback: URI, allowedOrigins: Set<HttpsOrigin>): URI =
    url?.let { runCatching { URI(it) }.getOrNull() }
        ?.takeIf { uri -> allowedOrigins.any { it.allows(uri) } } ?: fallback

private val CHALLENGE_TITLES = listOf(
    "just a moment", "attention required", "checking your browser", "security check",
    "请稍候", "安全检查", "正在验证", "ddos-guard",
)

internal fun isChallengeTitle(title: String): Boolean = CHALLENGE_TITLES.any { title.contains(it, ignoreCase = true) }

private fun HttpsOrigin.allows(uri: URI): Boolean {
    val declared = URI(canonical)
    return uri.scheme.equals("https", ignoreCase = true) && uri.userInfo == null &&
        declared.host.equals(uri.host, ignoreCase = true) &&
        (if (uri.port == -1) 443 else uri.port) == (if (declared.port == -1) 443 else declared.port)
}

/**
 * Host-owned GET retry after a user-completed verified session. Direct HttpURLConnection remains
 * first; this transport only runs when classified Home/Search/Detail/Directory/Chapter/shelf reads
 * still see a challenge. HTML never leaves the host, and HXP code never receives the WebView.
 */
class VerifiedBrowserGetTransport(
    context: Context,
    private val sourceId: String,
    private val allowedOrigins: Set<HttpsOrigin>,
    private val idleBrowser: IdleBrowserSlot,
) : HostHttpTransport, java.io.Closeable {
    private val appContext = context.applicationContext
    private val credentials = SourceCredentialStore(appContext)
    private val credentialPartitions = allowedOrigins.sortedBy { it.canonical }.map { SourceCredentialPartition(sourceId, it) }
    private var nextRequestAt = 0L
    private var pacingMillis = MIN_INTERVAL_MS
    private var lastFetchAt = 0L
    private var burst = 0
    private var pendingCapture: CancellableContinuation<String>? = null
    @Volatile private var closed = false

    override fun close() {
        closed = true
        idleBrowser.scope.launch {
            ControlledWebLoginSession.withBrowserCleanup {
                if (idleBrowser.current?.owner === this@VerifiedBrowserGetTransport) idleBrowser.evict()
            }
        }
    }


    override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
        if (closed) throw HostNetworkException(HostNetworkError.TRANSPORT)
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
        var activeWebView: WebView? = null
        var failure: Throwable? = null
        try {
            if (closed) throw HostNetworkException(HostNetworkError.TRANSPORT)
            val key = credentialSnapshotKey()
            val sessions = restoreSessions(origin)
            if (credentialSnapshotKey() != key) throw HostNetworkException(HostNetworkError.TRANSPORT)
            val previous = idleBrowser.current
            val view = if (previous != null && previous.owner === this && previous.sourceId == sourceId &&
                previous.origins == allowedOrigins && previous.credentialSnapshotKey == key) {
                idleBrowser.take()
                previous.view.also { activeWebView = it }.apply { settings.javaScriptEnabled = true; onResume() }
            } else {
                idleBrowser.evict()
                restoreCookies(sessions)
                WebView(appContext).also { activeWebView = it }.apply {
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        mediaPlaybackRequiresUserGesture = true
                        setSupportMultipleWindows(false)
                        userAgentString = sessions.firstOrNull { it.first == origin }?.second?.userAgent
                            ?: sessions.first().second.userAgent
                    }
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                    measure(
                        android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
                    )
                    layout(0, 0, 1080, 1920)
                }
            }
            activeWebView = view
            var mainFrameError: Throwable? = null
            val finished = Channel<Unit>(Channel.CONFLATED)
            view.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (activeWebView !== view) return true
                    val error = HostNetworkException(HostNetworkError.TRANSPORT)
                    activeWebView = null
                    try {
                        (view.parent as? ViewGroup)?.removeView(view)
                        view.destroy()
                    } finally {
                        finished.close(error)
                        pendingCapture?.let { continuation ->
                            pendingCapture = null
                            if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                        }
                    }
                    return true
                }

                override fun shouldOverrideUrlLoading(view: WebView, webRequest: WebResourceRequest): Boolean =
                    activeWebView !== view || runCatching { URI(webRequest.url.toString()) }.getOrNull()
                        ?.let { uri -> allowedOrigins.none { it.allows(uri) } } != false

                override fun onPageFinished(view: WebView, url: String) {
                    if (activeWebView === view && view.url == url) finished.trySend(Unit)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (isActiveMainFrameError(view, activeWebView, request)) {
                        mainFrameError = HostNetworkException(HostNetworkError.TRANSPORT)
                        finished.trySend(Unit)
                    }
                }
            }
            val extraHeaders = request.referrer?.let { mapOf("Referer" to it.toASCIIString()) }.orEmpty()
            if (extraHeaders.isEmpty()) view.loadUrl(request.url.toString()) else view.loadUrl(request.url.toString(), extraHeaders)
            val isCurrent = { activeWebView === view && !closed }
            awaitSettled(finished, view, request.timeoutMs, isCurrent) { mainFrameError }
            val html = captureHtml(view, request.maxResponseBytes)
            mainFrameError?.let { throw it }
            if (!isCurrent()) throw HostNetworkException(HostNetworkError.TRANSPORT)
            if (pageMarkersOf(html).contains(ACCESS_DENIED_MARKER)) {
                noteBlocked()
                throw HostNetworkException(HostNetworkError.TRANSPORT)
            }
            noteServed()
            val renewedKey = persistCookies(sessions, view.settings.userAgentString.orEmpty(), isCurrent, key)
            if (!isCurrent()) throw HostNetworkException(HostNetworkError.TRANSPORT)
            if (credentialSnapshotKey() != renewedKey) throw HostNetworkException(HostNetworkError.TRANSPORT)
            val bytes = encode(html, request.decode)
            if (bytes.size > request.maxResponseBytes) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
            val resolvedUrl = settledAllowedUrl(view.url, request.url, allowedOrigins)
            // Only a fully completed request may leave behind an idle browser. The identity is
            // recaptured after cookie renewal, whose encrypted revision may have changed.
            view.stopLoading()
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (idleBrowser.current?.view === view) {
                        idleBrowser.take()
                        view.destroy()
                        idleBrowser.scope.launch {
                            ControlledWebLoginSession.withBrowserCleanup {
                                if (idleBrowser.current == null) clearBrowserCookies()
                            }
                        }
                    }
                    return true
                }
            }
            view.settings.javaScriptEnabled = false
            view.onPause()
            idleBrowser.retain(WarmBrowser(this, sourceId, allowedOrigins.toSet(), renewedKey, view))
            activeWebView = null
            return HostHttpResponse(
                status = 200,
                finalUrl = resolvedUrl,
                headers = HostResponseHeaders.of("content-type" to "text/html; charset=${charsetName(request.decode)}"),
                bytes = bytes,
            )
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (failure != null) try {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    try { idleBrowser.evict() } finally {
                        val view = activeWebView
                        activeWebView = null
                        try { view?.let(::releaseView) } finally { clearBrowserCookies() }
                    }
                }
            } catch (cleanupFailure: Throwable) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            }
        }
    }

    private fun credentialSnapshotKey(): List<String?> = buildList {
        add(credentials.privatePartition(sourceId))
        credentialPartitions.forEach { add(credentials.recordRevision(it)) }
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
            view.loadUrl("about:blank")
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
        expectedKey: List<String?>,
    ): List<String?> {
        val completion = currentCoroutineContext()
        completion.ensureActive()
        if (!isCurrent()) throw HostNetworkException(HostNetworkError.TRANSPORT)
        val includeMetadata = sessions.all { it.second.cookieInfo != null } &&
            ControlledWebLoginSession.isCookieMetadataSupported()
        val candidates = try {
            sessions.mapNotNull { (origin, session) ->
                if (session.cookieInfo != null && !includeMetadata) return@mapNotNull null
                val captured = captureBrowserCookies(origin, userAgent.ifBlank { session.userAgent }, includeMetadata)
                    ?: return@mapNotNull null
                if (captured == session) null else SourceCredentialPartition(sourceId, origin) to captured
            }
        } catch (_: CookieMetadataCompletionException) {
            // A read cannot silently complete legacy custody or discard prior full metadata.
            return expectedKey
        }
        // No mutation means no exclusive owner, invalidation, encryption or fsync.
        if (candidates.isEmpty()) return expectedKey
        return credentials.withExclusiveAccess {
            completion.ensureActive()
            if (!isCurrent() || credentialSnapshotKey() != expectedKey) throw HostNetworkException(HostNetworkError.TRANSPORT)
            val store = VerifiedBrowserSessionStore(credentials)
            candidates.forEach { (partition, session) ->
                completion.ensureActive()
                if (store.getSnapshot(partition)?.session != session) store.put(partition, session)
            }
            credentialSnapshotKey()
        }
    }

    private suspend fun awaitSettled(
        finished: Channel<Unit>,
        view: WebView,
        timeoutMs: Int,
        isCurrent: () -> Boolean,
        mainFrameError: () -> Throwable?,
    ) {
        val settled = withTimeoutOrNull(timeoutMs.coerceIn(3_000, 25_000).toLong()) {
            finished.receive()
            delay(SETTLE_MS)
            while (true) {
                if (!isCurrent()) throw HostNetworkException(HostNetworkError.TRANSPORT)
                mainFrameError()?.let { throw it }
                val interstitial = suspendCancellableCoroutine<Boolean> { continuation ->
                    view.evaluateJavascript(CHALLENGE_SCRIPT) { value ->
                        if (continuation.isActive) continuation.resume(value == "true")
                    }
                }
                if (!isCurrent()) throw HostNetworkException(HostNetworkError.TRANSPORT)
                mainFrameError()?.let { throw it }
                if (view.progress == 100 && !isChallengeTitle(view.title.orEmpty()) && !interstitial) return@withTimeoutOrNull true
                delay(CHALLENGE_POLL_MS)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        if (settled != true) throw HostNetworkException(HostNetworkError.TRANSPORT)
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

    /** The application owns one idle slot. Browser operations use it under the shared session lock on Main. */
    class IdleBrowserSlot {
        internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        internal var current: WarmBrowser? = null
            private set
        private var idleEviction: Job? = null

        internal fun take(): WarmBrowser? {
            val idle = current
            current = null
            idleEviction?.cancel()
            idleEviction = null
            return idle
        }

        internal fun retain(idle: WarmBrowser) {
            current = idle
            idleEviction = scope.launch {
                delay(IDLE_TIMEOUT_MS)
                ControlledWebLoginSession.withIdleBrowser { if (current === idle) evict() }
            }
        }

        internal suspend fun evict() = withContext(NonCancellable + Dispatchers.Main.immediate) {
            val idle = take() ?: return@withContext
            try { idle.owner.releaseView(idle.view) } finally { clearBrowserCookies() }
        }
    }

    internal class WarmBrowser(
        val owner: VerifiedBrowserGetTransport,
        val sourceId: String,
        val origins: Set<HttpsOrigin>,
        val credentialSnapshotKey: List<String?>,
        val view: WebView,
    )

    private companion object {
        const val IDLE_TIMEOUT_MS = 90_000L
        const val CHALLENGE_POLL_MS = 350L
        const val CHALLENGE_SCRIPT = """(function(){var c=document.getElementById('challenge-running')||document.getElementById('challenge-form')||document.getElementById('cf-challenge-running');var s=document.querySelector('script[src*="/cdn-cgi/challenge-platform/"]');return Boolean(c||document.querySelector('meta[http-equiv="refresh" i]')||(s&&((document.body?(document.body.innerText||document.body.textContent||''):'').length<256)));})()"""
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
