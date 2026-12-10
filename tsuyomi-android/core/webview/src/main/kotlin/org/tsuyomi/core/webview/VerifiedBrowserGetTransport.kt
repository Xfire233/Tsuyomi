/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.webview

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.tsuyomi.core.network.HostBrowserTextResponse
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.network.HostSourceTransport
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.security.SourceCredentialHandoverKind
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import kotlin.coroutines.resume

internal fun isActiveMainFrameError(view: WebView, activeWebView: WebView?, request: WebResourceRequest?): Boolean =
    view === activeWebView && request?.isForMainFrame == true

private val CHALLENGE_TITLES = listOf(
    "just a moment", "attention required", "checking your browser", "security check",
    "请稍候", "安全检查", "安全验证", "正在验证",
    "請稍候", "安全檢查", "安全驗證", "正在驗證", "ddos-guard",
)

internal fun isChallengeTitle(title: String): Boolean = CHALLENGE_TITLES.any { title.contains(it, ignoreCase = true) }

internal fun resolvedVerifiedGetFinalUrl(requestUrl: URI, normalizedRequestUrl: String, documentPageUrl: String): URI =
    if (sameChallengeTarget(documentPageUrl, normalizedRequestUrl)) requestUrl else URI(documentPageUrl)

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
    private val onChallengeDetected: () -> Unit = {},
) : HostSourceTransport, java.io.Closeable {
    private val appContext = context.applicationContext
    private val credentials = SourceCredentialStore(appContext)
    private val handoverGeneration = credentials.handoverState(sourceId).generation
    private val credentialPartitions = allowedOrigins.sortedBy { it.canonical }.map { SourceCredentialPartition(sourceId, it) }
    private var nextRequestAt = 0L
    private var pacingMillis = MIN_INTERVAL_MS
    private var lastFetchAt = 0L
    private var burst = 0
    private var pendingCapture: CancellableContinuation<String>? = null
    private val persistedTransportSessions = mutableMapOf<String, VerifiedBrowserSession>()
    @Volatile private var closed = false

    override fun close() {
        closed = true
        idleBrowser.scope.launch {
            ControlledWebLoginSession.withBrowserCleanup {
                if (idleBrowser.current?.owner === this@VerifiedBrowserGetTransport) idleBrowser.evict()
            }
        }
    }


    override suspend fun execute(request: HostHttpRequest): HostBrowserTextResponse {
        if (closed) throw HostNetworkException(HostNetworkError.TRANSPORT)
        if (request.method != NetworkMethod.GET || request.body != null) {
            throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
        }
        val origin = allowedOrigins.firstOrNull { it.allows(request.url) }
            ?: throw HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN)
        pace()
        val response = ControlledWebLoginSession.withIdleBrowser {
            withContext(Dispatchers.Main) { fetch(request, origin) }
        } ?: throw HostNetworkException(HostNetworkError.TRANSPORT)
        currentCoroutineContext().ensureActive()
        if (closed) throw HostNetworkException(HostNetworkError.TRANSPORT)
        return response
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetch(request: HostHttpRequest, origin: HttpsOrigin): HostBrowserTextResponse {
        var activeWebView: WebView? = null
        var failure: Throwable? = null
        try {
            if (closed) throw HostNetworkException(HostNetworkError.TRANSPORT)
            val (key, restored) = withContext(Dispatchers.IO) {
                try {
                    val snapshotKey = credentialSnapshotKey()
                    val loaded = restoreSessions(origin)
                    if (credentialSnapshotKey() != snapshotKey) throw HostNetworkException(HostNetworkError.TRANSPORT)
                    snapshotKey to loaded
                } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                    throw HostNetworkException(HostNetworkError.TRANSPORT)
                }
            }
            val sessions = restored.map { it.origin to it.session }
            val previous = idleBrowser.current
            val view = if (previous != null && previous.owner === this && previous.sourceId == sourceId &&
                previous.origins == allowedOrigins && previous.credentialSnapshotKey == key) {
                idleBrowser.take()
                previous.view.also { activeWebView = it }.apply { settings.javaScriptEnabled = true; onResume() }
            } else {
                idleBrowser.evict()
                persistedTransportSessions.clear()
                restored.forEach { persistedTransportSessions[it.origin.canonical] = it.session }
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
            val navigation = VerifiedPageNavigationTracker()
            val requestUrl = URI(buildString {
                append(origin.canonical)
                append(request.url.rawPath.ifEmpty { "/" })
                request.url.rawQuery?.let { append('?').append(it) }
            }).toASCIIString()
            val priorRendererId = previous?.takeIf { it.view === view }?.rendererId
            var mainFrameError: HostNetworkException? = null
            var frameEpoch = 0L
            var frameUrl: String? = null
            var mainFrameHttpError = false
            var inChallengeTransition = false
            var pageReadyToCommit = false
            var committed: CommittedBrowserDocument? = null
            var committedAt = 0L
            var previousRendererId = priorRendererId
            fun retireDocument() {
                frameEpoch++
                frameUrl = null
                pageReadyToCommit = false
                committed = null
            }
            fun syncSameDocumentChallengeUrl(candidateUrl: String?): Boolean {
                val current = candidateUrl ?: return false
                if (!isChallengeQueryStrip(frameUrl, current)) return false
                if (!navigation.onSameDocumentChallengeUrl(current)) return false
                frameUrl = current
                committed = committed?.let { existing ->
                    if (isChallengeQueryStrip(existing.pageUrl, current)) CommittedBrowserDocument(current, existing.rendererId)
                    else existing
                }
                return true
            }
            fun resolveCallbackUrl(callbackUrl: String?, observedUrl: String?): String? {
                if (observedUrl != null) syncSameDocumentChallengeUrl(observedUrl)
                return if (observedUrl != null && observedUrl == frameUrl && isChallengeQueryStrip(callbackUrl, observedUrl)) {
                    observedUrl
                } else callbackUrl
            }
            fun allowedUrl(url: String?): String? = url?.substringBefore('#')?.takeIf { target ->
                runCatching { URI(target) }.getOrNull()?.let { uri -> allowedOrigins.any { it.allows(uri) } } == true
            }
            view.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (activeWebView !== view) return true
                    val error = HostNetworkException(HostNetworkError.TRANSPORT)
                    activeWebView = null
                    mainFrameError = error
                    retireDocument()
                    navigation.clear()
                    try {
                        (view.parent as? ViewGroup)?.removeView(view)
                        view.destroy()
                    } finally {
                        pendingCapture?.let { continuation ->
                            pendingCapture = null
                            if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                        }
                    }
                    return true
                }

                override fun shouldOverrideUrlLoading(view: WebView, webRequest: WebResourceRequest): Boolean {
                    if (activeWebView !== view || closed) return true
                    val url = allowedUrl(webRequest.url.toString())
                    if (webRequest.isForMainFrame) {
                        val previousUrl = frameUrl
                        val previousTitle = view.title.orEmpty()
                        retireDocument()
                        val challengeNav = url != null && navigation.matchesTarget(url) && (
                            mainFrameHttpError || inChallengeTransition || hasCloudflareChallengeQuery(url) ||
                                hasCloudflareChallengeQuery(previousUrl) || isChallengeTitle(previousTitle)
                            )
                        if (challengeNav) inChallengeTransition = true
                        if (url == null || (webRequest.method != "GET" && !challengeNav) ||
                            !navigation.onMainFrameNavigation(
                                url,
                                webRequest.isRedirect,
                                webRequest.hasGesture(),
                                allowReload = true,
                                allowChallenge = challengeNav,
                            )
                        ) {
                            navigation.clear()
                            mainFrameError = HostNetworkException(HostNetworkError.TRANSPORT)
                            return true
                        }
                    }
                    return url == null
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    if (activeWebView !== view || closed) return
                    val previousHttpError = mainFrameHttpError
                    val previousUrl = frameUrl
                    val previousChallenge = inChallengeTransition
                    val previousTitle = view.title.orEmpty()
                    retireDocument()
                    mainFrameHttpError = false
                    val target = allowedUrl(url)
                    if (target == null) {
                        navigation.clear()
                        mainFrameError = HostNetworkException(HostNetworkError.TRANSPORT)
                        view.stopLoading()
                        return
                    }
                    val challengeNav = navigation.matchesTarget(target) && (
                        previousHttpError || previousChallenge || hasCloudflareChallengeQuery(target) ||
                            hasCloudflareChallengeQuery(previousUrl) || isChallengeTitle(previousTitle)
                        )
                    inChallengeTransition = challengeNav
                    frameUrl = target
                    navigation.onPageStarted(
                        target,
                        allowedUrl(view.originalUrl),
                        allowReload = true,
                        allowChallenge = challengeNav,
                    )
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (isActiveMainFrameError(view, activeWebView, request) && allowedUrl(request.url.toString()) == frameUrl) {
                        mainFrameHttpError = true
                    }
                }

                private fun probeCommit(view: WebView, target: String) {
                    if (activeWebView !== view || closed || mainFrameError != null) return
                    if (target != frameUrl || target != allowedUrl(view.url) || committed != null) return
                    val epoch = frameEpoch
                    navigation.onPageCommitted(target, allowedUrl(view.originalUrl))
                    if (navigation.bindingFor(target)?.requestUrl != requestUrl) return
                    view.evaluateJavascript(browserDocumentScript(target, requireReady = false)) { rendererId ->
                        if (activeWebView !== view || closed || mainFrameError != null || frameEpoch != epoch ||
                            committed != null || target != allowedUrl(view.url) || rendererId == null || !rendererId.isBrowserDocumentId() ||
                            rendererId == previousRendererId
                        ) return@evaluateJavascript
                        committed = CommittedBrowserDocument(target, rendererId)
                        committedAt = SystemClock.uptimeMillis()
                        previousRendererId = rendererId
                    }
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                    if (activeWebView !== view || closed || mainFrameError != null || isReload) return
                    val target = allowedUrl(url) ?: return
                    if (target != allowedUrl(view.url)) return
                    if (syncSameDocumentChallengeUrl(target) && committed == null && pageReadyToCommit) {
                        probeCommit(view, target)
                    }
                }

                override fun onPageCommitVisible(view: WebView, url: String) {
                    val observed = allowedUrl(view.url)
                    val target = resolveCallbackUrl(allowedUrl(url), observed) ?: return
                    if (target == frameUrl && target == observed) pageReadyToCommit = true
                    probeCommit(view, target)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    val observed = allowedUrl(view.url)
                    val target = resolveCallbackUrl(allowedUrl(url), observed) ?: return
                    if (target == frameUrl && target == observed) pageReadyToCommit = true
                    probeCommit(view, target)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (isActiveMainFrameError(view, activeWebView, request)) {
                        retireDocument()
                        navigation.clear()
                        mainFrameError = HostNetworkException(HostNetworkError.TRANSPORT)
                    }
                }
            }
            val preLoadKey = withContext(Dispatchers.IO) {
                try { credentialSnapshotKey() }
                catch (_: org.tsuyomi.core.security.CredentialStorageException) { throw HostNetworkException(HostNetworkError.TRANSPORT) }
            }
            if (preLoadKey != key) throw HostNetworkException(HostNetworkError.TRANSPORT)
            navigation.start(requestUrl)
            val extraHeaders = request.referrer?.let { mapOf("Referer" to it.toASCIIString()) }.orEmpty()
            if (extraHeaders.isEmpty()) view.loadUrl(requestUrl) else view.loadUrl(requestUrl, extraHeaders)
            fun checkActive() {
                mainFrameError?.let { throw it }
                if (activeWebView !== view || closed || !currentCredentialGeneration()) throw HostNetworkException(HostNetworkError.TRANSPORT)
            }
            fun isCurrent(document: CommittedBrowserDocument): Boolean =
                activeWebView === view && !closed && mainFrameError == null && committed === document &&
                    allowedUrl(view.url) == document.pageUrl && navigation.bindingFor(document.pageUrl)?.requestUrl == requestUrl &&
                    currentCredentialGeneration()

            val (document, response) = awaitReadableResponse(
                view, request, requestUrl,
                {
                    syncSameDocumentChallengeUrl(allowedUrl(view.url))
                    committed?.takeIf { SystemClock.uptimeMillis() - committedAt >= SETTLE_MS }
                },
                ::checkActive, ::isCurrent,
            )
            fun stillCurrent(): Boolean {
                syncSameDocumentChallengeUrl(allowedUrl(view.url))
                val current = committed ?: return false
                return current.rendererId == document.rendererId && isCurrent(current)
            }
            if (!stillCurrent()) throw HostNetworkException(HostNetworkError.TRANSPORT)
            if (pageMarkersOf(response.text).contains(ACCESS_DENIED_MARKER)) {
                noteBlocked()
                throw HostNetworkException(HostNetworkError.TRANSPORT)
            }
            noteServed()
            // Persist rotated WAF/clearance cookies into the generation- and base-revision-bound
            // `.refresh` AEAD overlay without modifying `.record` or retiring active sessions.
            val postReadKey = withContext(Dispatchers.IO) {
                try { credentialSnapshotKey() }
                catch (_: org.tsuyomi.core.security.CredentialStorageException) { throw HostNetworkException(HostNetworkError.TRANSPORT) }
            }
            if (!stillCurrent() || postReadKey != key) throw HostNetworkException(HostNetworkError.TRANSPORT)
            persistTransportCookies(view, restored)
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
            idleBrowser.retain(WarmBrowser(this, sourceId, allowedOrigins.toSet(), key, view, document.rendererId))
            activeWebView = null
            return response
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

    private fun currentCredentialGeneration(): Boolean = credentials.handoverState(sourceId).let {
        it.kind == SourceCredentialHandoverKind.READY && it.generation == handoverGeneration
    }

    private fun credentialSnapshotKey(): List<String?> = buildList {
        if (!currentCredentialGeneration()) throw HostNetworkException(HostNetworkError.TRANSPORT)
        add(handoverGeneration)
        credentialPartitions.forEach { add(credentials.recordRevision(it)) }
        if (!currentCredentialGeneration()) throw HostNetworkException(HostNetworkError.TRANSPORT)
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

    private data class RestoredSession(
        val origin: HttpsOrigin,
        val baseRevision: String,
        val baseHasMetadata: Boolean,
        val session: VerifiedBrowserSession,
    )

    private fun restoreSessions(initial: HttpsOrigin): List<RestoredSession> {
        val store = VerifiedBrowserSessionStore(credentials)
        fun load(origin: HttpsOrigin): RestoredSession? {
            val partition = SourceCredentialPartition(sourceId, origin)
            val base = store.getSnapshot(partition) ?: return null
            val effective = store.getEffectiveSession(partition) ?: base.session
            return RestoredSession(origin, base.storageRevision, base.session.cookieInfo != null, effective)
        }
        val initialSession = load(initial) ?: throw HostNetworkException(HostNetworkError.TRANSPORT)
        return buildList {
            add(initialSession)
            allowedOrigins.forEach { origin ->
                if (origin.canonical == initial.canonical) return@forEach
                load(origin)
                    ?.takeIf { it.session.userAgent == initialSession.session.userAgent }
                    ?.let(::add)
            }
        }
    }

    private suspend fun persistTransportCookies(view: WebView, restored: List<RestoredSession>) {
        val userAgent = view.settings.userAgentString?.takeIf(String::isNotBlank) ?: return
        val metadataSupported = cookieMetadataSupported()
        val updates = restored.mapNotNull { entry ->
            if (entry.session.userAgent != userAgent) return@mapNotNull null
            if (entry.baseHasMetadata && !metadataSupported) return@mapNotNull null
            val captured = try {
                captureBrowserCookies(entry.origin, userAgent, includeMetadata = entry.baseHasMetadata)
            } catch (_: CookieMetadataCompletionException) {
                null
            } ?: return@mapNotNull null
            if (captured == persistedTransportSessions[entry.origin.canonical]) return@mapNotNull null
            entry to captured
        }
        if (updates.isEmpty()) return
        val persisted = withContext(Dispatchers.IO) {
            val store = VerifiedBrowserSessionStore(credentials)
            updates.filter { (entry, captured) ->
                try {
                    store.putTransportRefresh(
                        SourceCredentialPartition(sourceId, entry.origin),
                        handoverGeneration,
                        entry.baseRevision,
                        captured,
                    )
                } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                    false
                }
            }
        }
        persisted.forEach { (entry, captured) ->
            persistedTransportSessions[entry.origin.canonical] = captured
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
                            else continuation.resumeWith(Result.failure(HostNetworkException(HostNetworkError.TRANSPORT)))
                        }
                    }
                }
            }
        }
        cookies.flush()
    }


    private suspend fun awaitReadableResponse(
        view: WebView,
        request: HostHttpRequest,
        normalizedRequestUrl: String,
        committed: () -> CommittedBrowserDocument?,
        checkActive: () -> Unit,
        isCurrent: (CommittedBrowserDocument) -> Boolean,
    ): Pair<CommittedBrowserDocument, HostBrowserTextResponse> {
        var sawChallenge = false
        var interactiveChallengeSinceMs: Long? = null
        val result = withTimeoutOrNull(request.timeoutMs.coerceIn(3_000, 25_000).toLong()) {
            while (true) {
                checkActive()
                val document = committed()
                if (document != null && isCurrent(document)) {
                    val challengeProbe = document.probeScript(requireReady = true, result = CHALLENGE_SCRIPT)
                    val ready = evaluateDocument(view, challengeProbe) == "false"
                    checkActive()
                    val titleBlocked = isChallengeTitle(view.title.orEmpty())
                    if (ready && isCurrent(document) && !titleBlocked) {
                        interactiveChallengeSinceMs = null
                        val captured = evaluateDocument(view, captureBrowserDocumentScript(request.maxResponseBytes, true, document))
                        checkActive()
                        if (!isCurrent(document) || captured == "null") {
                            val updated = committed()
                            if (updated != null && updated !== document && updated.rendererId == document.rendererId) continue
                            throw HostNetworkException(HostNetworkError.TRANSPORT)
                        }
                        val stillReady = evaluateDocument(view, challengeProbe)
                        checkActive()
                        if (!isCurrent(document) || stillReady == "null") {
                            val updated = committed()
                            if (updated != null && updated !== document && updated.rendererId == document.rendererId) continue
                            throw HostNetworkException(HostNetworkError.TRANSPORT)
                        }
                        if (stillReady == "false" && !isChallengeTitle(view.title.orEmpty())) {
                            val finalUrl = resolvedVerifiedGetFinalUrl(request.url, normalizedRequestUrl, document.pageUrl)
                            return@withTimeoutOrNull document to captureText(captured, finalUrl, request.maxResponseBytes)
                        }
                    } else if (isCurrent(document) && (!ready || titleBlocked)) {
                        sawChallenge = true
                        val interactive = evaluateDocument(
                            view,
                            document.probeScript(requireReady = false, result = INTERACTIVE_CHALLENGE_SCRIPT),
                        ) == "true"
                        checkActive()
                        if (interactive) {
                            val now = SystemClock.uptimeMillis()
                            val since = interactiveChallengeSinceMs ?: now.also { interactiveChallengeSinceMs = it }
                            if (now - since >= INTERACTIVE_CHALLENGE_FAIL_FAST_MS) {
                                Log.w(WEBVIEW_TIMING_TAG, "interactive-challenge-fail-fast elapsed=${now - since}ms")
                                onChallengeDetected()
                                throw HostNetworkException(HostNetworkError.TRANSPORT)
                            }
                        } else {
                            interactiveChallengeSinceMs = null
                        }
                    }
                }
                delay(CHALLENGE_POLL_MS)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        if (result != null) return result
        if (sawChallenge) onChallengeDetected()
        throw HostNetworkException(HostNetworkError.TRANSPORT)
    }

    private suspend fun evaluateDocument(view: WebView, script: String): String = try {
        suspendCancellableCoroutine { continuation ->
            pendingCapture = continuation
            view.evaluateJavascript(script) { value -> if (continuation.isActive) continuation.resume(value ?: "null") }
        }
    } finally {
        pendingCapture = null
    }

    private fun captureText(rawResult: String, finalUrl: URI, maxBytes: Int): HostBrowserTextResponse {
        val payload = runCatching { JSONObject(rawResult) }.getOrNull() ?: throw HostNetworkException(HostNetworkError.DECODE)
        if (payload.optBoolean("oversized")) throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
        if (payload.optBoolean("malformed")) throw HostNetworkException(HostNetworkError.DECODE)
        val text = if (payload.has("text") && !payload.isNull("text")) {
            try { payload.getString("text") } catch (_: org.json.JSONException) { throw HostNetworkException(HostNetworkError.DECODE) }
        } else throw HostNetworkException(HostNetworkError.DECODE)
        if (text.isBlank()) throw HostNetworkException(HostNetworkError.TRANSPORT)
        val contentType = if (payload.has("contentType") && !payload.isNull("contentType")) {
            try { payload.getString("contentType") } catch (_: org.json.JSONException) { throw HostNetworkException(HostNetworkError.DECODE) }
        } else throw HostNetworkException(HostNetworkError.DECODE)
        if (contentType != "text/html" && contentType != "application/json" && contentType != "text/plain") {
            throw HostNetworkException(HostNetworkError.DECODE)
        }
        return HostBrowserTextResponse(
            status = 200,
            finalUrl = finalUrl,
            headers = HostResponseHeaders.of("content-type" to "$contentType; charset=utf-8"),
            text = text,
        ).also { it.requireWithin(maxBytes) }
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
        val rendererId: String?,
    )

    private companion object {
        const val IDLE_TIMEOUT_MS = 90_000L
        const val CHALLENGE_POLL_MS = 350L
        /** Keep the short challenge grace, measured from commit rather than completion of subresources. */
        const val SETTLE_MS = 250L
        const val CHALLENGE_SCRIPT = """var c=document.getElementById('challenge-running')||document.getElementById('challenge-form')||document.getElementById('cf-challenge-running');var s=Array.prototype.some.call(document.querySelectorAll('script[src*="/cdn-cgi/challenge-platform/"]'),function(el){return !/\/cdn-cgi\/challenge-platform\/(?:h\/[\w-]+\/)?scripts\/jsd\//i.test(el.getAttribute('src')||'');});return Boolean(c||document.querySelector('meta[http-equiv="refresh" i]')||(s&&((document.body?(document.body.innerText||document.body.textContent||''):'').length<256)));"""
        /** Short grace for auto-passing managed Turnstile before failing fast to visible manual verification. */
        const val INTERACTIVE_CHALLENGE_FAIL_FAST_MS = 3_500L
        const val INTERACTIVE_CHALLENGE_SCRIPT = """return Boolean(document.querySelector('iframe[src*="challenges.cloudflare.com"],input[name="cf-turnstile-response"],.cf-turnstile,iframe[src*="hcaptcha.com"],iframe[src*="recaptcha"]'));"""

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
