/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.webview

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

data class CapturedVerifiedPage(
    val requestUrl: String,
    val pageUrl: String,
    val html: String,
) {
    init {
        require(requestUrl.isNotBlank())
        require(pageUrl.isNotBlank())
        require(html.isNotBlank())
    }
}

internal data class VerifiedPageNavigationBinding(
    val requestUrl: String,
    val pageUrl: String,
)

internal class VerifiedPageNavigationTracker {
    private var requestUrl: String? = null
    private var currentPageUrl: String? = null
    private var expectedPageUrl: String? = null
    private var settled = false
    private var automaticRedirectAvailable = false
    private var exact = false

    fun start(requestUrl: String, exact: Boolean = false) {
        require(requestUrl.isNotBlank())
        this.requestUrl = requestUrl
        this.exact = exact
        currentPageUrl = null
        expectedPageUrl = requestUrl
        settled = false
        automaticRedirectAvailable = true
    }

    fun onMainFrameNavigation(targetUrl: String, isRedirect: Boolean, hasGesture: Boolean) {
        val request = requestUrl ?: return
        if (exact && (targetUrl != request || isRedirect)) { clear(); return }
        when {
            settled && currentPageUrl == targetUrl -> Unit
            settled && automaticRedirectAvailable && isRedirect && !hasGesture -> {
                expectedPageUrl = targetUrl
                settled = false
                automaticRedirectAvailable = false
            }
            settled -> clear()
            currentPageUrl == null && targetUrl == request -> expectedPageUrl = targetUrl
            // A site script may reload the exact request before its first document commits.
            !hasGesture && targetUrl == request && currentPageUrl == request -> expectedPageUrl = targetUrl
            isRedirect -> {
                expectedPageUrl = targetUrl
                automaticRedirectAvailable = false
            }
            else -> clear()
        }
    }

    fun onPageStarted(targetUrl: String) {
        val request = requestUrl ?: return
        if (exact && targetUrl != request) { clear(); return }
        when {
            settled && currentPageUrl == targetUrl -> settled = false
            settled -> clear()
            expectedPageUrl == targetUrl || targetUrl == requestUrl -> {
                currentPageUrl = targetUrl
                expectedPageUrl = null
            }
            currentPageUrl != null -> {
                // Android WebView does not consistently call shouldOverrideUrlLoading for server
                // redirects. After the explicit load has started, another allowed top-frame start
                // is therefore part of that same redirect chain.
                currentPageUrl = targetUrl
                expectedPageUrl = null
                automaticRedirectAvailable = false
            }
            else -> Unit
        }
    }

    fun onPageCommitted(targetUrl: String) {
        if (requestUrl != null && currentPageUrl == targetUrl && expectedPageUrl == null) {
            settled = true
        }
    }

    fun bindingFor(pageUrl: String): VerifiedPageNavigationBinding? {
        val request = requestUrl ?: return null
        return pageUrl
            .takeIf { settled && expectedPageUrl == null && currentPageUrl == it }
            ?.let { VerifiedPageNavigationBinding(request, it) }
    }

    fun clear() {
        requestUrl = null
        currentPageUrl = null
        expectedPageUrl = null
        settled = false
        automaticRedirectAvailable = false
    }
}

/** Maps a legacy HTTP navigation back onto an explicitly declared default-port HTTPS origin. */
internal fun upgradeDeclaredHttpsNavigation(
    uri: Uri,
    allowedOrigins: Set<HttpsOrigin>,
    isForMainFrame: Boolean,
): Uri? {
    val targetPort = uri.port
    if (!isForMainFrame ||
        !uri.scheme.equals("http", ignoreCase = true) ||
        uri.host.isNullOrBlank() ||
        uri.userInfo != null ||
        (targetPort != -1 && targetPort != 80)
    ) {
        return null
    }
    val declared = allowedOrigins
        .asSequence()
        .map { Uri.parse(it.canonical) }
        .firstOrNull { origin ->
            val originPort = origin.port
            origin.host?.equals(uri.host, ignoreCase = true) == true &&
                (originPort == -1 || originPort == 443)
        }
        ?: return null
    return uri.buildUpon()
        .scheme("https")
        .encodedAuthority(declared.encodedAuthority)
        .fragment(null)
        .build()
}

/**
 * A user-visible, one-at-a-time login/verification session. Web content is never exposed to an HXP;
 * declared-origin request cookies and the exact current WebView user agent are encrypted into one
 * source/origin partition only after explicit user completion or host-owned verification renewal.
 */
class ControlledWebLoginSession(
    private val context: Context,
    private val sourceId: String,
    private val allowedOrigins: Set<HttpsOrigin>,
    private val credentials: SourceCredentialStore,
    private val onBlockedNavigation: (Uri) -> Unit = {},
    private val requireCookieMetadata: Boolean = false,
    private val onRenderProcessGone: () -> Unit = {},
    private val idleBrowser: VerifiedBrowserGetTransport.IdleBrowserSlot? = null,
    private val restoreIncompleteSession: Boolean = true,
) {
    private var webView: WebView? = null
    private val pendingCaptures = mutableSetOf<CancellableContinuation<String>>()
    private var active = false
    private var rendererGone = false
    private var ownsGlobalSession = false
    private var replayedLegacyCookies = false
    private val cleanup = Mutex()
    private var pendingInitialUrl: String? = null
    private var pendingBindVerifiedPage = false
    private var mainFrameGeneration = 0L
    private var committedGeneration: Long? = null
    private var finishedGeneration: Long? = null
    private var mainFrameFailed = false
    private var mainFrameUrl: String? = null
    private val verifiedPageNavigation = VerifiedPageNavigationTracker()

    init {
        require(sourceId.isNotBlank())
        require(allowedOrigins.isNotEmpty())
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun open(initialUrl: String, bindAsVerifiedPage: Boolean = false): WebView {
        check(!active) { "Session is already active" }
        check(!rendererGone) { "Verification renderer is unavailable; open a new session" }
        if (requireCookieMetadata && !isCookieMetadataSupported()) {
            throw CookieMetadataCompletionException(CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER)
        }
        GLOBAL_SESSION.lock(this)
        ownsGlobalSession = true
        try {
            withContext(Dispatchers.Main.immediate) { idleBrowser?.evict() }
            val initial = requireAllowed(Uri.parse(initialUrl))
            clearGlobalCookies()
            val restoredSessions = verifiedSessionsFor(initial)
            replayedLegacyCookies = restoredSessions.any { it.second.cookieInfo == null }
            val initialOrigin = requireNotNull(originOf(initial))
            val restoredUserAgent = restoredSessions
                .firstOrNull { (origin, _) -> origin.canonical == initialOrigin.canonical }
                ?.second
                ?.userAgent
            val view = WebView(context)
            webView = view
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = true
                if (!restoreIncompleteSession) cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                setSupportMultipleWindows(false)
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                if (restoredUserAgent != null) userAgentString = restoredUserAgent
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
            view.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    // Close and renderer loss both retire the identity before doing any cleanup.
                    if (webView !== view) return true
                    rendererGone = true
                    active = false
                    webView = null
                    pendingInitialUrl = null
                    pendingBindVerifiedPage = false
                    mainFrameFailed = true
                    retireDocument()
                    verifiedPageNavigation.clear()
                    try {
                        try {
                            (view.parent as? ViewGroup)?.removeView(view)
                        } finally {
                            // An unusable renderer must not receive stop/load/cache calls.
                            view.destroy()
                        }
                    } finally {
                        failPendingCaptures()
                        try {
                            this@ControlledWebLoginSession.onRenderProcessGone()
                        } finally {
                            dispose()
                        }
                    }
                    return true
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (webView !== view || !active) return true
                    if (request.isForMainFrame) retireDocument()
                    val target = request.url
                    val upgraded = upgradeDeclaredHttpsNavigation(
                        target,
                        allowedOrigins,
                        request.isForMainFrame,
                    )
                    if (upgraded != null) {
                        val upgradedUrl = normalizedAllowedUrl(upgraded)
                        verifiedPageNavigation.onMainFrameNavigation(
                            upgradedUrl,
                            request.isRedirect,
                            request.hasGesture(),
                        )
                        view.loadUrl(upgradedUrl)
                        return true
                    }
                    if (!isAllowed(target)) {
                        if (request.isForMainFrame) verifiedPageNavigation.clear()
                        onBlockedNavigation(target)
                        return true
                    }
                    if (request.isForMainFrame) {
                        verifiedPageNavigation.onMainFrameNavigation(
                            normalizedAllowedUrl(target),
                            request.isRedirect,
                            request.hasGesture(),
                        )
                    }
                    return false
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    if (webView !== view || !active) return
                    mainFrameGeneration++
                    retireDocument()
                    mainFrameFailed = false
                    val target = Uri.parse(url)
                    val upgraded = upgradeDeclaredHttpsNavigation(
                        target,
                        allowedOrigins,
                        isForMainFrame = true,
                    )
                    if (upgraded != null) {
                        val upgradedUrl = normalizedAllowedUrl(upgraded)
                        verifiedPageNavigation.onMainFrameNavigation(
                            upgradedUrl,
                            isRedirect = true,
                            hasGesture = false,
                        )
                        view.stopLoading()
                        view.loadUrl(upgradedUrl)
                        return
                    }
                    if (!isAllowed(target)) {
                        verifiedPageNavigation.clear()
                        onBlockedNavigation(target)
                        view.stopLoading()
                        return
                    }
                    val pageUrl = normalizedAllowedUrl(target)
                    verifiedPageNavigation.onPageStarted(pageUrl)
                    mainFrameUrl = pageUrl
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (webView !== view || !active) return
                    if (request.isForMainFrame) {
                        mainFrameFailed = true
                        // Keep the received document available for explicit signed parsing.
                        finishedGeneration = null
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (webView !== view || !active) return
                    if (request.isForMainFrame) {
                        mainFrameFailed = true
                        retireDocument()
                    }
                }

                override fun onPageCommitVisible(view: WebView, url: String) {
                    if (webView !== view || !active) return
                    val pageUrl = allowedDocumentUrl(url) ?: return
                    if (mainFrameUrl != pageUrl || allowedDocumentUrl(view.url) != pageUrl) return
                    verifiedPageNavigation.onPageCommitted(pageUrl)
                    committedGeneration = mainFrameGeneration
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (webView !== view || !active || mainFrameFailed) return
                    val pageUrl = allowedDocumentUrl(url) ?: return
                    if (mainFrameUrl == pageUrl && allowedDocumentUrl(view.url) == pageUrl) {
                        finishedGeneration = mainFrameGeneration
                    }
                }
            }
            cleanup.withLock {
                // A render-loss cleanup cannot release the shared jar while replay is suspended.
                restoreCookies(restoredSessions)
                check(webView === view && !rendererGone) { "Verification renderer is unavailable" }
            }
            active = true
            pendingInitialUrl = initial.toString()
            pendingBindVerifiedPage = bindAsVerifiedPage
            view.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        dispatchPendingLoad(view)
                    }

                    override fun onViewDetachedFromWindow(v: View) = Unit
                },
            )
            if (view.isAttachedToWindow) {
                dispatchPendingLoad(view)
            }
            return view
        } catch (failure: Throwable) {
            close(failure)
            throw failure
        }
    }

    // Transient proof at the credential owner; never returned to a caller or written to a shelf.
    private var favoritePreviewSession: VerifiedBrowserSession? = null
    private var favoritePreviewChanged = false

    fun observeFavoritePreviewSession(url: String) {
        val current = favoritePreviewCandidate(url)
        if (current == null || favoritePreviewSession?.let { it != current } == true) favoritePreviewChanged = true
        favoritePreviewSession = current
    }

    fun canSaveFavoritePreview(url: String): Boolean = !favoritePreviewChanged && favoritePreviewSession?.let {
        it == favoritePreviewCandidate(url)
    } == true

    fun savedFavoritePreviewRevision(url: String): String? {
        if (!canSaveFavoritePreview(url)) return null
        val origin = originOf(Uri.parse(url)) ?: return null
        val saved = VerifiedBrowserSessionStore(credentials).getSnapshot(SourceCredentialPartition(sourceId, origin)) ?: return null
        return saved.storageRevision.takeIf { saved.session.requestCookies == favoritePreviewSession?.requestCookies &&
            saved.session.userAgent == favoritePreviewSession?.userAgent }
    }

    private fun favoritePreviewCandidate(url: String): VerifiedBrowserSession? {
        val view = webView ?: return null
        if (exactRequestedDocumentGeneration() == null || view.url != url) return null
        val origin = originOf(Uri.parse(url))?.takeIf { it in allowedOrigins } ?: return null
        val root = captureBrowserCookies(origin, view.settings.userAgentString.orEmpty(), includeMetadata = false) ?: return null
        return root.takeIf { it.requestCookies == CookieManager.getInstance().getCookie(url) }
    }

    /** User or host-owned renewal completion. Stores no undeclared-origin cookies and clears WebView state. */
    suspend fun finish(preserveProvenAccount: Boolean = false, favoritePreviewUrl: String? = null,
        onFavoritePreviewSaved: (String) -> Unit = {}): Boolean {
        var failure: Throwable? = null
        try {
            val completion = currentCoroutineContext()
            val view = checkNotNull(webView) { "Session is not active" }
            check(active && ownsGlobalSession) { "Session is not active" }
            view.stopLoading()
            credentials.withExclusiveAccess {
                completion.ensureActive()
                check(active && ownsGlobalSession && webView === view) { "Session is not active" }
                if (favoritePreviewUrl != null && !canSaveFavoritePreview(favoritePreviewUrl)) incompleteCookieCapture()
                val metadataSupported = isCookieMetadataSupported()
                if (requireCookieMetadata && !metadataSupported) {
                    throw CookieMetadataCompletionException(CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER)
                }
                val includeMetadata = !replayedLegacyCookies && metadataSupported
                val sessions = VerifiedBrowserSessionStore(credentials)
                val candidates = allowedOrigins.mapNotNull { origin ->
                    val partition = SourceCredentialPartition(sourceId, origin)
                    val previous = sessions.getSnapshot(partition)?.session
                    val captured = captureBrowserCookies(origin, view.settings.userAgentString.orEmpty(), includeMetadata)
                    if (previous?.cookieInfo != null && !includeMetadata) {
                        if (metadataSupported) incompleteCookieCapture()
                        throw CookieMetadataCompletionException(CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER)
                    }
                    if (captured == null && (previous?.cookieInfo != null || requireCookieMetadata && previous != null)) {
                        incompleteCookieCapture()
                    }
                    captured?.let { partition to it }
                }
                if (requireCookieMetadata && candidates.isEmpty()) incompleteCookieCapture()
                if (favoritePreviewUrl != null) {
                    val origin = originOf(Uri.parse(favoritePreviewUrl))
                    if (candidates.none { (partition, candidate) -> partition.origin == origin &&
                            candidate.requestCookies == favoritePreviewSession?.requestCookies && candidate.userAgent == favoritePreviewSession?.userAgent })
                        incompleteCookieCapture()
                }
                if (!preserveProvenAccount) {
                    sessions.clearDurableAccounts(allowedOrigins.map { SourceCredentialPartition(sourceId, it) })
                    // Logout must not replay the old encrypted jar on the next native read.
                    allowedOrigins.filter { origin -> candidates.none { it.first.origin == origin } }
                        .forEach { sessions.delete(SourceCredentialPartition(sourceId, it)) }
                }
                // Validate every candidate before replacing any encrypted partition. Writes remain
                // individually atomic, not a cross-origin transaction.
                candidates.forEach { (partition, session) ->
                    completion.ensureActive()
                    check(active && ownsGlobalSession && webView === view) { "Session is not active" }
                    sessions.put(partition, session, renewCachePartition = !preserveProvenAccount)
                }
                if (favoritePreviewUrl != null) onFavoritePreviewSaved(requireNotNull(savedFavoritePreviewRevision(favoritePreviewUrl)))
            }
            check(active && ownsGlobalSession && webView === view) { "Session is not active" }
            return true
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            close(failure)
        }
    }

    /** Current committed main-frame identity, independent of subresource loading. */
    fun documentGeneration(): Long? = committedGeneration.takeIf { committedUrl() != null }

    /** Only the initial exact requested document is eligible for automatic Search return. */
    fun initialRequestedDocumentGeneration(): Long? = exactRequestedDocumentGeneration()?.takeIf { it == 1L }

    /** Credential renewal retains its separate full-load requirement. */
    fun renewalGeneration(): Long? = exactRequestedDocumentGeneration()?.takeIf {
        finishedGeneration == it && webView?.progress == 100
    }

    private fun exactRequestedDocumentGeneration(): Long? {
        if (mainFrameFailed) return null
        val pageUrl = committedUrl() ?: return null
        return committedGeneration.takeIf { verifiedPageNavigation.bindingFor(pageUrl)?.requestUrl == pageUrl }
    }

    private fun committedUrl(): String? {
        if (!active || committedGeneration != mainFrameGeneration) return null
        return mainFrameUrl?.takeIf { webView?.url?.substringBefore('#') == it }
    }

    private fun retireDocument() {
        committedGeneration = null
        finishedGeneration = null
        mainFrameUrl = null
    }

    suspend fun automaticFinish() {
        check(!requireCookieMetadata) { "Cookie metadata completion requires explicit user completion" }
        finish(preserveProvenAccount = true)
    }

    suspend fun cancel() = close()

    /** Route disposal must outlive the composition scope so immediate re-entry waits for cleanup. */
    fun dispose() {
        CLEANUP_SCOPE.launch { close() }
    }

    /** Explicitly loads the paused GET so allowed-origin redirects retain auditable provenance. */
    fun openVerifiedPage(requestUrl: String, exact: Boolean = false, current: () -> Boolean = { true }) {
        val view = checkNotNull(webView) { "Session is not active" }
        check(active) { "Session is not active" }
        val normalizedRequest = normalizedAllowedUrl(Uri.parse(requestUrl))
        pendingInitialUrl = null
        pendingBindVerifiedPage = false
        retireDocument()
        view.stopLoading()
        verifiedPageNavigation.clear()
        view.post {
            if (!active || webView !== view || !current()) return@post
            verifiedPageNavigation.start(normalizedRequest, exact = exact)
            view.loadUrl(normalizedRequest)
        }
    }

    /** Captures the current allowed top-frame DOM in memory, or returns null if it is not ready or was replaced. */
    suspend fun captureCurrentPage(
        maxBytes: Int,
        rawTextDocument: Boolean = false,
        requireRequestBinding: Boolean = false,
    ): CapturedVerifiedPage? {
        require(maxBytes in 1..MAX_SNAPSHOT_BYTES)
        val view = webView ?: return null
        val pageUrl = committedUrl() ?: return null
        val generation = mainFrameGeneration
        val binding = verifiedPageNavigation.bindingFor(pageUrl)
        if (requireRequestBinding && (binding == null || mainFrameFailed)) return null
        var capture: CancellableContinuation<String>? = null
        val rawResult = try {
            suspendCancellableCoroutine<String> { continuation ->
                capture = continuation
                pendingCaptures.add(continuation)
                view.evaluateJavascript(
                    """(function() {
                        if (window.location.href.split('#')[0] !== ${JSONObject.quote(pageUrl)} ||
                            document.readyState === 'loading') return null;
                        var root = document.documentElement;
                        var type = (document.contentType || '').split(';')[0].toLowerCase();
                        var body = document.body;
                        var html = $rawTextDocument && (type === 'application/json' || type === 'text/plain')
                            ? (body ? (body.innerText || body.textContent || '') : '')
                            : (root ? root.outerHTML : '');
                        var oversized = new Blob([html]).size > $maxBytes;
                        return JSON.stringify({html: oversized ? null : html, oversized: oversized});
                    })()""",
                ) { value -> if (continuation.isActive) continuation.resume(value) }
            }
        } finally {
            capture?.let(pendingCaptures::remove)
        }
        if (webView !== view || mainFrameGeneration != generation || committedUrl() != pageUrl ||
            verifiedPageNavigation.bindingFor(pageUrl) != binding || (requireRequestBinding && mainFrameFailed) || rawResult == "null"
        ) return null
        val payload = when (val value = JSONTokener(rawResult).nextValue()) {
            is JSONObject -> value
            is String -> JSONObject(value)
            else -> throw IllegalStateException("WebView snapshot is unavailable")
        }
        require(!payload.getBoolean("oversized")) { "WebView snapshot exceeds the response limit" }
        val html = payload.optString("html")
        require(html.isNotBlank()) { "WebView snapshot is empty" }
        require(html.encodeToByteArray().size <= maxBytes) { "WebView snapshot exceeds the response limit" }
        return CapturedVerifiedPage(
            requestUrl = binding?.requestUrl ?: pageUrl,
            pageUrl = pageUrl,
            html = html,
        )
    }

    private fun failPendingCaptures() {
        val captures = pendingCaptures.toList()
        pendingCaptures.clear()
        captures.forEach { continuation ->
            if (continuation.isActive) continuation.resumeWith(Result.failure(
                IllegalStateException("Verification page is no longer active"),
            ))
        }
    }

    private suspend fun close(failure: Throwable? = null) {
        try {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                cleanup.withLock {
                    favoritePreviewSession = null
                    favoritePreviewChanged = false
                    if (!ownsGlobalSession && !active && webView == null) return@withLock
                    pendingInitialUrl = null
                    pendingBindVerifiedPage = false
                    val view = webView
                    webView = null
                    active = false
                    retireDocument()
                    failPendingCaptures()
                    try {
                        try {
                            view?.apply {
                                (parent as? ViewGroup)?.removeView(this)
                                try {
                                    stopLoading()
                                    clearHistory()
                                    clearCache(true)
                                } finally {
                                    destroy()
                                }
                            }
                        } finally {
                            clearGlobalCookies()
                        }
                    } finally {
                        verifiedPageNavigation.clear()
                        active = false
                        releaseGlobalSession()
                    }
                }
            }
        } catch (cleanupFailure: Throwable) {
            if (failure == null) throw cleanupFailure
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        }
    }

    private fun releaseGlobalSession() {
        if (!ownsGlobalSession) return
        ownsGlobalSession = false
        GLOBAL_SESSION.unlock(this)
    }

    private fun requireAllowed(uri: Uri): Uri = uri.takeIf(::isAllowed)
        ?: throw IllegalArgumentException("Navigation origin is not declared")

    private fun normalizedAllowedUrl(uri: Uri): String = requireAllowed(uri)
        .buildUpon()
        .fragment(null)
        .build()
        .toString()

    private fun isAllowed(uri: Uri): Boolean {
        val origin = originOf(uri) ?: return false
        return allowedOrigins.any { it.canonical == origin.canonical }
    }

    private fun originOf(uri: Uri): HttpsOrigin? {
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.userInfo != null) {
            return null
        }
        return runCatching {
            HttpsOrigin("https://${uri.host}${if (uri.port in 1..65535 && uri.port != 443) ":${uri.port}" else ""}")
        }.getOrNull()
    }

    private fun allowedDocumentUrl(url: String?): String? = url?.takeIf { isAllowed(Uri.parse(it)) }?.substringBefore('#')

    private fun verifiedSessionsFor(initial: Uri): List<Pair<HttpsOrigin, VerifiedBrowserSession>> {
        return runCatching {
            val initialOrigin = requireNotNull(originOf(initial))
            val sessions = VerifiedBrowserSessionStore(credentials)
            val initialSession = sessions.getSnapshot(SourceCredentialPartition(sourceId, initialOrigin))?.session
                ?: return emptyList()
            buildList {
                add(initialOrigin to initialSession)
                allowedOrigins.forEach { origin ->
                    if (origin.canonical == initialOrigin.canonical) return@forEach
                    sessions.getSnapshot(SourceCredentialPartition(sourceId, origin))
                        ?.session
                        ?.takeIf { it.userAgent == initialSession.userAgent }
                        ?.let { add(origin to it) }
                }
            }.filter { (_, session) -> (!requireCookieMetadata && restoreIncompleteSession) || session.cookieInfo != null }
        }.getOrDefault(emptyList())
    }

    private fun dispatchPendingLoad(view: WebView) {
        val url = pendingInitialUrl ?: return
        val bind = pendingBindVerifiedPage
        pendingInitialUrl = null
        pendingBindVerifiedPage = false
        view.post {
            if (!active || webView !== view) return@post
            if (bind) {
                verifiedPageNavigation.start(normalizedAllowedUrl(Uri.parse(url)))
            }
            view.loadUrl(url)
        }
    }


    private suspend fun restoreCookies(sessions: List<Pair<HttpsOrigin, VerifiedBrowserSession>>) {
        val cookies = CookieManager.getInstance()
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

    private suspend fun clearGlobalCookies() = clearBrowserCookies()

    companion object {
        private val GLOBAL_SESSION = Mutex()
        private val CLEANUP_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        internal const val MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024

        fun isCookieMetadataSupported(): Boolean = cookieMetadataSupported()

        internal suspend fun <T> withBrowserCleanup(block: suspend () -> T): T {
            GLOBAL_SESSION.lock(VerifiedBrowserGetTransport::class.java)
            try { return withContext(Dispatchers.Main.immediate) { block() } }
            finally { GLOBAL_SESSION.unlock(VerifiedBrowserGetTransport::class.java) }
        }

        internal suspend fun <T> withIdleBrowser(block: suspend () -> T): T? {
            if (!GLOBAL_SESSION.tryLock(VerifiedBrowserGetTransport::class.java)) return null
            try {
                return block()
            } finally {
                GLOBAL_SESSION.unlock(VerifiedBrowserGetTransport::class.java)
            }
        }
    }
}
