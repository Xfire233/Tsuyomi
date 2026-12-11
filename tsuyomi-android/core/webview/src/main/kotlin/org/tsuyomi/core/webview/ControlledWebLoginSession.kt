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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import org.tsuyomi.core.security.SourceCredentialHandoverBinding
import org.tsuyomi.core.security.SourceCredentialHandoverKind
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.json.JSONObject
import org.tsuyomi.core.network.responseUtf8Size
import kotlin.coroutines.resume
import kotlin.coroutines.cancellation.CancellationException

data class CapturedVerifiedPage(
    val requestUrl: String,
    val pageUrl: String,
    val html: String,
    val contentType: String = "text/html",
) {
    init {
        require(requestUrl.isNotBlank())
        require(pageUrl.isNotBlank())
        require(html.isNotBlank())
        require(contentType == "text/html" || contentType == "application/json" || contentType == "text/plain")
    }
}

enum class VerifiedPageCaptureFailure { RESPONSE_LIMIT, MALFORMED }

class VerifiedPageCaptureException(val reason: VerifiedPageCaptureFailure) : IllegalArgumentException(reason.name)

/** Native callbacks identify the navigation; renderer time origin distinguishes same-URL documents. */
internal class CommittedBrowserDocument(val pageUrl: String, val rendererId: String) {
    fun probeScript(requireReady: Boolean, result: String = "return documentId;"): String =
        browserDocumentScript(pageUrl, requireReady, "if (documentId !== $rendererId) return null; $result")
}

internal fun browserDocumentScript(pageUrl: String, requireReady: Boolean, result: String = "return documentId;"): String =
    """(function() {
        if (window !== window.top || location.href.split('#')[0] !== ${JSONObject.quote(pageUrl)}) return null;
        if ($requireReady && (document.readyState === 'loading' || !document.body)) return null;
        var documentId = performance.timeOrigin;
        if (!Number.isFinite(documentId)) return null;
        $result
    })()"""

internal fun String.isBrowserDocumentId(): Boolean = toDoubleOrNull()?.isFinite() == true

/** Bound the callback before serialization without constructing a second body just to count it. */
internal fun captureBrowserDocumentScript(maxBytes: Int, rawTextDocument: Boolean, document: CommittedBrowserDocument): String =
    document.probeScript(requireReady = true, result = """
        var type = (document.contentType || '').split(';')[0].toLowerCase();
        var raw = $rawTextDocument && (type === 'application/json' || type === 'text/plain');
        var element = raw ? document.body : document.documentElement;
        var text = element ? (raw ? element.textContent : element.outerHTML) : '';
        var size = 0;
        for (var i = 0; i < text.length; i++) {
            var c = text.charCodeAt(i);
            if (c < 0x80) size += 1;
            else if (c < 0x800) size += 2;
            else if (c >= 0xd800 && c <= 0xdbff) {
                var low = text.charCodeAt(++i);
                if (!(low >= 0xdc00 && low <= 0xdfff)) return {malformed: true};
                size += 4;
            } else if (c >= 0xdc00 && c <= 0xdfff) return {malformed: true};
            else size += 3;
            if (size > $maxBytes) return {oversized: true};
        }
        return {text: text, contentType: raw ? type : 'text/html'};
    """)

internal data class VerifiedPageNavigationBinding(
    val requestUrl: String,
    val pageUrl: String,
)

private val CLOUDFLARE_CHALLENGE_PARAM = Regex("^__cf_chl_[a-z0-9_]+$", RegexOption.IGNORE_CASE)

private fun countCloudflareChallengeParams(url: String): Int {
    val withoutFragment = url.substringBefore('#')
    val queryStart = withoutFragment.indexOf('?')
    if (queryStart < 0) return 0
    return withoutFragment.substring(queryStart + 1).split('&').count { part ->
        CLOUDFLARE_CHALLENGE_PARAM.matches(part.substringBefore('='))
    }
}

fun stripCloudflareChallengeQuery(url: String): String {
    val withoutFragment = url.substringBefore('#')
    val queryStart = withoutFragment.indexOf('?')
    if (queryStart < 0) return withoutFragment
    val base = withoutFragment.substring(0, queryStart)
    val rawQuery = withoutFragment.substring(queryStart + 1)
    if (rawQuery.isEmpty()) return withoutFragment
    val parts = rawQuery.split('&')
    if (parts.none { CLOUDFLARE_CHALLENGE_PARAM.matches(it.substringBefore('=')) }) return withoutFragment
    val kept = parts.filter { part ->
        val name = part.substringBefore('=')
        name.isNotEmpty() && !CLOUDFLARE_CHALLENGE_PARAM.matches(name)
    }
    return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
}

internal fun hasCloudflareChallengeQuery(url: String?): Boolean =
    url != null && countCloudflareChallengeParams(url) > 0

internal fun sameChallengeTarget(first: String?, second: String?): Boolean =
    first != null && second != null &&
        stripCloudflareChallengeQuery(first).removeSuffix("?") == stripCloudflareChallengeQuery(second).removeSuffix("?")

internal fun isChallengeQueryStrip(previousUrl: String?, currentUrl: String?): Boolean =
    previousUrl != null && currentUrl != null && previousUrl != currentUrl &&
        sameChallengeTarget(previousUrl, currentUrl) &&
        countCloudflareChallengeParams(currentUrl) < countCloudflareChallengeParams(previousUrl)

internal class VerifiedPageNavigationTracker {
    private var requestUrl: String? = null
    private var currentPageUrl: String? = null
    private var expectedPageUrl: String? = null
    private var settled = false
    private var automaticRedirectAvailable = false
    private var exact = false
    private var needsOriginalUrl = false
    val isTracking: Boolean get() = requestUrl != null
    val isExact: Boolean get() = exact

    fun matchesTarget(targetUrl: String): Boolean = requestUrl != null && (
        sameChallengeTarget(targetUrl, currentPageUrl) ||
            sameChallengeTarget(targetUrl, expectedPageUrl) ||
            sameChallengeTarget(targetUrl, requestUrl)
        )

    fun start(requestUrl: String, exact: Boolean = false) {
        require(requestUrl.isNotBlank())
        this.requestUrl = requestUrl
        this.exact = exact
        needsOriginalUrl = false
        currentPageUrl = null
        expectedPageUrl = requestUrl
        settled = false
        automaticRedirectAvailable = true
    }

    fun onMainFrameNavigation(
        targetUrl: String,
        isRedirect: Boolean,
        hasGesture: Boolean,
        allowReload: Boolean = false,
        allowChallenge: Boolean = false,
    ): Boolean {
        val request = requestUrl ?: return false
        if (exact && (hasGesture || targetUrl != request || isRedirect)) { clear(); return false }
        if (!exact && allowChallenge && matchesTarget(targetUrl)) {
            expectedPageUrl = targetUrl
            settled = false
            needsOriginalUrl = false
            return true
        }
        if (hasGesture) { clear(); return false }
        when {
            isRedirect && (!settled || automaticRedirectAvailable) -> {
                expectedPageUrl = targetUrl
                settled = false
                automaticRedirectAvailable = false
            }
            !isRedirect && (!settled || allowReload) && (targetUrl == expectedPageUrl || targetUrl == currentPageUrl) -> {
                expectedPageUrl = targetUrl
                settled = false
            }
            else -> clear()
        }
        return requestUrl != null
    }

    private fun matchesOriginalRequest(originalUrl: String?): Boolean =
        if (exact) originalUrl == requestUrl else sameChallengeTarget(originalUrl, requestUrl)

    fun onSameDocumentChallengeUrl(targetUrl: String): Boolean {
        if (exact || requestUrl == null || expectedPageUrl != null) return false
        if (!isChallengeQueryStrip(currentPageUrl, targetUrl)) return false
        currentPageUrl = targetUrl
        return true
    }

    fun onUpgradedRedirect(targetUrl: String, originalUrl: String?) {
        if (originalUrl == null || !matchesOriginalRequest(originalUrl)) { clear(); return }
        onMainFrameNavigation(targetUrl, isRedirect = true, hasGesture = false)
        needsOriginalUrl = false // The host-controlled HTTPS load becomes WebView's new original URL.
    }

    fun onPageStarted(
        targetUrl: String,
        originalUrl: String? = null,
        allowReload: Boolean = false,
        allowChallenge: Boolean = false,
    ) {
        val request = requestUrl ?: return
        if (exact && targetUrl != request) { clear(); return }
        if (!exact && allowChallenge && matchesTarget(targetUrl)) {
            currentPageUrl = targetUrl
            expectedPageUrl = null
            settled = false
            needsOriginalUrl = false
            return
        }
        when {
            settled && allowReload && currentPageUrl == targetUrl -> settled = false
            settled -> clear()
            expectedPageUrl == targetUrl || expectedPageUrl == null && targetUrl == request && currentPageUrl == request -> {
                currentPageUrl = targetUrl
                expectedPageUrl = null
            }
            expectedPageUrl != null && targetUrl == currentPageUrl -> Unit // A late start for the redirect's previous target.
            currentPageUrl != null || matchesOriginalRequest(originalUrl) -> {
                // Some providers omit redirect callbacks. The native original URL, not another
                // allowed top-frame start by itself, must link the commit to the request.
                currentPageUrl = targetUrl
                expectedPageUrl = null
                needsOriginalUrl = true
                automaticRedirectAvailable = false
            }
        }
    }

    fun onPageCommitted(targetUrl: String, originalUrl: String? = null) {
        if (requestUrl == null || currentPageUrl != targetUrl || expectedPageUrl != null) return
        if (needsOriginalUrl && !matchesOriginalRequest(originalUrl)) { clear(); return }
        needsOriginalUrl = false
        settled = true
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
        needsOriginalUrl = false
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

/** No persistence authority. Null entries are observed empty roots, not logout evidence. */
class BrowserCredentialCapture internal constructor(
    val sessions: Map<String, VerifiedBrowserSession?>,
    val metadataFailure: CookieMetadataCompletionFailure?,
    val current: () -> Boolean,
)

/**
 * User-visible, one-at-a-time verification. Stages only declared-origin browser state;
 * the app's trusted custody boundary decides whether and how to accept it.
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
    private val handoverBinding: SourceCredentialHandoverBinding? = null,
    private val restoreSavedCredentials: Boolean = true,
    private val credentialOrigins: Set<HttpsOrigin> = allowedOrigins,
) {
    private var webView: WebView? = null
    private val pendingCaptures = mutableSetOf<CancellableContinuation<String>>()
    private var active = false
    private var rendererGone = false
    private var ownsGlobalSession = false
    private var replayedLegacyCookies = false
    private val allowedCanonicalOrigins = allowedOrigins.mapTo(linkedSetOf()) { it.canonical }
    private var restoredOrigins = emptySet<String>()
    val hasRestoredCredentials: Boolean get() = restoredOrigins.isNotEmpty()
    private var pageLeftOpeningLineage = false
    var openedGeneration: String? = null
        private set
    var openedRevisions: Map<String, String?> = emptyMap()
        private set
    var openedForReverification: Boolean = false
        private set
    private val cleanup = Mutex()
    private var pendingInitialUrl: String? = null
    private var pendingBindVerifiedPage = false
    private var mainFrameGeneration = 0L
    private var documentEpoch = 0L
    private var committedDocument: CommittedBrowserDocument? = null
    private var previousRendererId: String? = null
    private var previousCommittedUrl: String? = null
    private var lastStartedUrl: String? = null
    private var sameUrlReload = false
    private var pendingVerifiedPageLoad = false
    private var boundCapture: CommittedBrowserDocument? = null
    private var commitVisibleGeneration: Long? = null
    private var finishedGeneration: Long? = null
    private var mainFrameFailed = false
    private var mainFrameUrl: String? = null
    private var failedMainFrameUrl: String? = null
    private var inChallengeTransition = false
    private val verifiedPageNavigation = VerifiedPageNavigationTracker()

    init {
        require(sourceId.isNotBlank())
        require(allowedOrigins.isNotEmpty())
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun open(initialUrl: String, bindAsVerifiedPage: Boolean = false): WebView {
        check(!active) { "Session is already active" }
        check(!rendererGone) { "Verification renderer is unavailable; open a new session" }
        GLOBAL_SESSION.lock(this)
        ownsGlobalSession = true
        try {
            withContext(Dispatchers.Main.immediate) { idleBrowser?.evict() }
            val initial = requireAllowed(Uri.parse(initialUrl))
            clearGlobalCookies()
            val restoredSessions = credentials.withPublication {
                val state = credentials.handoverState(sourceId)
                openedGeneration = state.generation
                openedForReverification = state.kind == SourceCredentialHandoverKind.REVERIFICATION_REQUIRED
                openedRevisions = credentialOrigins.associate { origin ->
                    origin.canonical to credentials.recordRevision(SourceCredentialPartition(sourceId, origin))
                }
                if (restoreSavedCredentials && state.kind == SourceCredentialHandoverKind.READY &&
                    (state.binding == null || state.binding == handoverBinding)) verifiedSessionsFor(initial)
                else emptyList()
            }
            restoredOrigins = restoredSessions.mapTo(hashSetOf()) { it.first.canonical }
            replayedLegacyCookies = restoredSessions.any { it.second.cookieInfo == null }
            val restoredUserAgent = restoredSessions.firstOrNull()?.second?.userAgent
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
                    failedMainFrameUrl = null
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
                    val target = request.url
                    val allowedTarget = allowedDocumentUrl(target.toString())
                    val reloadingFailedDocument = mainFrameFailed && mainFrameUrl != null &&
                        mainFrameUrl == allowedTarget
                    val sameTargetChallenge = request.isForMainFrame && allowedTarget != null &&
                        isChallengeTransition(view, allowedTarget, mainFrameFailed, mainFrameUrl, inChallengeTransition)
                    if (request.isForMainFrame) retireDocument()
                    if (request.isForMainFrame && request.method != "GET") {
                        if (sameTargetChallenge) {
                            inChallengeTransition = true
                        } else {
                            inChallengeTransition = false
                            pageLeftOpeningLineage = true
                            verifiedPageNavigation.clear()
                        }
                    }
                    val upgraded = upgradeDeclaredHttpsNavigation(
                        target,
                        allowedOrigins,
                        request.isForMainFrame,
                    )
                    if (upgraded != null) {
                        val upgradedUrl = normalizedAllowedUrl(upgraded)
                        val challengeNav = sameTargetChallenge ||
                            isChallengeTransition(view, upgradedUrl, mainFrameFailed, mainFrameUrl, inChallengeTransition)
                        if (challengeNav) inChallengeTransition = true
                        verifiedPageNavigation.onMainFrameNavigation(
                            upgradedUrl,
                            request.isRedirect,
                            request.hasGesture(),
                            allowChallenge = challengeNav,
                        )
                        view.loadUrl(upgradedUrl)
                        return true
                    }
                    if (!isAllowed(target)) {
                        if (request.isForMainFrame) {
                            inChallengeTransition = false
                            verifiedPageNavigation.clear()
                        }
                        onBlockedNavigation(target)
                        return true
                    }
                    if (request.isForMainFrame) {
                        val normalizedTarget = normalizedAllowedUrl(target)
                        val challengeNav = sameTargetChallenge ||
                            isChallengeTransition(view, normalizedTarget, mainFrameFailed, mainFrameUrl, inChallengeTransition)
                        if (challengeNav) inChallengeTransition = true
                        verifiedPageNavigation.onMainFrameNavigation(
                            normalizedTarget,
                            request.isRedirect,
                            request.hasGesture(),
                            allowReload = reloadingFailedDocument,
                            allowChallenge = challengeNav,
                        )
                        if (!verifiedPageNavigation.isTracking) {
                            inChallengeTransition = false
                            pageLeftOpeningLineage = true
                        }
                    }
                    return false
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    if (webView !== view || !active) return
                    // The real renewal flow can reload the exact URL after its HTTP challenge.
                    val previousFailed = mainFrameFailed
                    val previousUrl = mainFrameUrl
                    val previousChallenge = inChallengeTransition
                    val previousTitle = view.title.orEmpty()
                    val reloadingFailedDocument = previousFailed && previousUrl == url.substringBefore('#')
                    pendingVerifiedPageLoad = false
                    mainFrameGeneration++
                    retireDocument()
                    mainFrameFailed = false
                    failedMainFrameUrl = null
                    val target = Uri.parse(url)
                    val upgraded = upgradeDeclaredHttpsNavigation(
                        target,
                        allowedOrigins,
                        isForMainFrame = true,
                    )
                    if (upgraded != null) {
                        val upgradedUrl = normalizedAllowedUrl(upgraded)
                        verifiedPageNavigation.onUpgradedRedirect(upgradedUrl, allowedDocumentUrl(view.originalUrl))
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
                    sameUrlReload = previousCommittedUrl != null && previousCommittedUrl == pageUrl && lastStartedUrl == pageUrl
                    lastStartedUrl = pageUrl
                    val challengeNav = !verifiedPageNavigation.isExact && verifiedPageNavigation.matchesTarget(pageUrl) && (
                        previousFailed || previousChallenge || hasCloudflareChallengeQuery(pageUrl) ||
                            hasCloudflareChallengeQuery(previousUrl) || isChallengeTitle(previousTitle)
                        )
                    inChallengeTransition = challengeNav
                    verifiedPageNavigation.onPageStarted(
                        pageUrl,
                        allowedDocumentUrl(view.originalUrl),
                        allowReload = reloadingFailedDocument,
                        allowChallenge = challengeNav,
                    )
                    if (!verifiedPageNavigation.isTracking && (restoreIncompleteSession || mainFrameGeneration > 1L)) {
                        inChallengeTransition = false
                        pageLeftOpeningLineage = true
                    }
                    mainFrameUrl = pageUrl
                }
                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (webView !== view || !active) return
                    if (request.isForMainFrame && allowedDocumentUrl(request.url.toString()) == mainFrameUrl) {
                        mainFrameFailed = true
                        // Keep the received document available for explicit signed parsing.
                        finishedGeneration = null
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (webView !== view || !active) return
                    if (request.isForMainFrame) {
                        mainFrameFailed = true
                        failedMainFrameUrl = allowedDocumentUrl(request.url.toString()) ?: mainFrameUrl ?: lastStartedUrl
                        verifiedPageNavigation.clear()
                        retireDocument()
                    }
                }

                private fun probeCommit(view: WebView, pageUrl: String, fromPageFinished: Boolean) {
                    val epoch = documentEpoch
                    if (mainFrameUrl != pageUrl || allowedDocumentUrl(view.url) != pageUrl || committedDocument != null) return
                    verifiedPageNavigation.onPageCommitted(pageUrl, allowedDocumentUrl(view.originalUrl))
                    if (!verifiedPageNavigation.isTracking && (restoreIncompleteSession || mainFrameGeneration > 1L)) {
                        pageLeftOpeningLineage = true
                    }
                    val rejectPreviousRenderer = sameUrlReload
                    view.evaluateJavascript(browserDocumentScript(pageUrl, requireReady = false)) { rendererId ->
                        if (webView !== view || !active || documentEpoch != epoch || committedDocument != null ||
                            allowedDocumentUrl(view.url) != pageUrl || rendererId == null || !rendererId.isBrowserDocumentId() ||
                            (rejectPreviousRenderer && rendererId == previousRendererId)
                        ) return@evaluateJavascript
                        committedDocument = CommittedBrowserDocument(pageUrl, rendererId)
                        previousRendererId = rendererId
                        previousCommittedUrl = pageUrl
                        if (fromPageFinished && !mainFrameFailed) finishedGeneration = mainFrameGeneration
                    }
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                    if (webView !== view || !active || isReload) return
                    val pageUrl = allowedDocumentUrl(url) ?: return
                    if (allowedDocumentUrl(view.url) != pageUrl) return
                    if (syncSameDocumentChallengeUrl(pageUrl) && committedDocument == null &&
                        (commitVisibleGeneration == mainFrameGeneration || finishedGeneration == mainFrameGeneration)
                    ) {
                        probeCommit(view, pageUrl, fromPageFinished = finishedGeneration == mainFrameGeneration)
                    }
                }

                override fun onPageCommitVisible(view: WebView, url: String) {
                    if (webView !== view || !active) return
                    val observed = allowedDocumentUrl(view.url)
                    val pageUrl = resolveChallengeCallbackUrl(allowedDocumentUrl(url), observed) ?: return
                    if (mainFrameUrl == pageUrl && observed == pageUrl) commitVisibleGeneration = mainFrameGeneration
                    probeCommit(view, pageUrl, fromPageFinished = false)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (webView !== view || !active || pendingVerifiedPageLoad) return
                    val observed = allowedDocumentUrl(view.url)
                    val pageUrl = resolveChallengeCallbackUrl(allowedDocumentUrl(url), observed) ?: return
                    if (observed != pageUrl) return
                    // Ignore Chromium's trailing onPageFinished for a main-frame transport error retired in onReceivedError.
                    if (mainFrameFailed && mainFrameUrl == null && pageUrl == failedMainFrameUrl) return
                    if (mainFrameUrl != pageUrl) {
                        // BFCache back/forward navigation may deliver onPageFinished without onPageStarted.
                        mainFrameGeneration++
                        retireDocument()
                        mainFrameFailed = false
                        failedMainFrameUrl = null
                        sameUrlReload = false
                        lastStartedUrl = pageUrl
                        mainFrameUrl = pageUrl
                        verifiedPageNavigation.clear()
                        pageLeftOpeningLineage = true
                    }
                    if (committedDocument == null) probeCommit(view, pageUrl, fromPageFinished = true)
                    if (!mainFrameFailed) finishedGeneration = mainFrameGeneration
                    if (!mainFrameFailed && !hasCloudflareChallengeQuery(pageUrl) && !isChallengeTitle(view.title.orEmpty())) {
                        inChallengeTransition = false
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
        if (pageLeftOpeningLineage || !canSaveFavoritePreview(url)) return null
        val origin = originOf(Uri.parse(url)) ?: return null
        // A user-entered jar cannot claim a saved owner merely by matching Cookie and UA strings.
        if (origin.canonical !in restoredOrigins || openedRevisions[origin.canonical] !=
            credentials.recordRevision(SourceCredentialPartition(sourceId, origin))) return null
        val saved = VerifiedBrowserSessionStore(credentials).getSnapshot(SourceCredentialPartition(sourceId, origin)) ?: return null
        return saved.storageRevision.takeIf { saved.session.requestCookies == favoritePreviewSession?.requestCookies &&
            saved.session.userAgent == favoritePreviewSession?.userAgent }
    }

    private fun favoritePreviewCandidate(url: String): VerifiedBrowserSession? {
        val view = webView ?: return null
        if (exactRequestedDocumentGeneration() == null || currentDocument() !== boundCapture || view.url != url) return null
        val origin = originOf(Uri.parse(url))?.takeIf { it.canonical in allowedCanonicalOrigins } ?: return null
        val root = captureBrowserCookies(origin, view.settings.userAgentString.orEmpty(), includeMetadata = false) ?: return null
        return root.takeIf { it.requestCookies == CookieManager.getInstance().getCookie(url) }
    }

    /** A newly signed-in or differently scoped page cannot publish under an opening native lease. */
    suspend fun pageMatchesOpeningCredentials(page: CapturedVerifiedPage): Boolean {
        val origin = originOf(Uri.parse(page.pageUrl))?.takeIf { it.canonical in allowedCanonicalOrigins } ?: return false
        val epoch = documentEpoch
        val partition = SourceCredentialPartition(sourceId, origin)
        val seeded = origin.canonical in restoredOrigins
        val userAgent = webView?.settings?.userAgentString
        val matches = credentials.withPublication {
            val state = credentials.handoverState(sourceId)
            if (state.kind != SourceCredentialHandoverKind.READY || state.generation != openedGeneration ||
                state.binding != null && state.binding != handoverBinding) return@withPublication false
            val snapshot = VerifiedBrowserSessionStore(credentials).getSnapshot(partition)
            openedRevisions[origin.canonical] == snapshot?.storageRevision &&
                (snapshot == null || seeded && snapshot.session.userAgent == userAgent)
        }
        return matches && epoch == documentEpoch && !pageLeftOpeningLineage && boundDocumentGeneration(page.requestUrl) != null
    }

    /** An explicit save, or the exact document already admitted by the automatic renewal owner. */
    suspend fun captureCredentials(renewal: Boolean = false, requireBoundDocument: Boolean = renewal): BrowserCredentialCapture {
        val completion = currentCoroutineContext()
        val view = checkNotNull(webView) { "Session is not active" }
        val epoch = documentEpoch
        val document = if (requireBoundDocument) checkNotNull(boundCapture) { "No bound verification capture" } else null
        fun current(): Boolean = completion[Job]?.isActive != false && active && ownsGlobalSession &&
            webView === view && epoch == documentEpoch && (document == null ||
            currentDocument() === document && !mainFrameFailed && renewalGeneration() != null)
        if (!current()) throw CancellationException("Verification page was replaced")
        if (document != null) {
            val probe = document.probeScript(requireReady = true,
                result = "return document.readyState === 'complete' ? documentId : null;")
            if (evaluateDocument(view, probe) != document.rendererId || !current()) {
                throw CancellationException("Verification page was replaced")
            }
        }
        val metadataSupported = isCookieMetadataSupported()
        val includeMetadata = !replayedLegacyCookies && metadataSupported
        return try {
            val candidates = credentialOrigins.associate { origin ->
                val captured = if (origin.canonical in allowedCanonicalOrigins) {
                    captureBrowserCookies(origin, view.settings.userAgentString.orEmpty(), includeMetadata)
                } else null
                origin.canonical to captured
            }
            if (!current()) throw CancellationException("Verification page was replaced")
            val pageUrl = allowedDocumentUrl(view.url)
            val pageOrigin = pageUrl?.let { originOf(Uri.parse(it)) }?.canonical
            val pathOnly = pageUrl != null && pageOrigin != null && candidates.containsKey(pageOrigin) &&
                candidates[pageOrigin] == null && !CookieManager.getInstance().getCookie(pageUrl).isNullOrBlank()
            val failure = when {
                requireCookieMetadata && !metadataSupported -> CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER
                pathOnly -> CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE
                requireCookieMetadata && (!includeMetadata || candidates.values.all { it == null }) ->
                    CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE
                else -> null
            }
            BrowserCredentialCapture(candidates, failure, ::current)
        } catch (error: CookieMetadataCompletionException) {
            BrowserCredentialCapture(emptyMap(), error.reason, ::current)
        }
    }

    /** Current committed main-frame identity, independent of subresource loading. */
    fun documentGeneration(): Long? = mainFrameGeneration.takeIf { currentDocument() != null }

    fun currentAllowedUrl(): String? = if (!active) null else allowedDocumentUrl(webView?.url)

    fun boundDocumentGeneration(requestUrl: String): Long? {
        val document = currentDocument() ?: return null
        return mainFrameGeneration.takeIf { verifiedPageNavigation.bindingFor(document.pageUrl)?.requestUrl == requestUrl }
    }

    /** Only the initial exact requested document is eligible for automatic Search return. */
    fun initialRequestedDocumentGeneration(): Long? = exactRequestedDocumentGeneration()?.takeIf { it == 1L }

    /** Credential renewal retains its separate full-load requirement. */
    fun renewalGeneration(): Long? = exactRequestedDocumentGeneration()?.takeIf {
        finishedGeneration == it && webView?.progress == 100
    }

    private fun exactRequestedDocumentGeneration(): Long? {
        if (mainFrameFailed) return null
        val document = currentDocument() ?: return null
        return boundDocumentGeneration(document.pageUrl)
    }

    private fun syncSameDocumentChallengeUrl(candidateUrl: String?): Boolean {
        val current = candidateUrl ?: return false
        if (!isChallengeQueryStrip(mainFrameUrl, current)) return false
        if (!verifiedPageNavigation.onSameDocumentChallengeUrl(current)) return false
        if (committedDocument == null && previousCommittedUrl == current) sameUrlReload = true
        mainFrameUrl = current
        lastStartedUrl = current
        committedDocument = committedDocument?.let { existing ->
            if (isChallengeQueryStrip(existing.pageUrl, current)) {
                previousCommittedUrl = current
                CommittedBrowserDocument(current, existing.rendererId)
            } else existing
        }
        if (boundCapture != null && committedDocument?.rendererId == boundCapture?.rendererId) {
            boundCapture = committedDocument
        }
        return true
    }

    private fun resolveChallengeCallbackUrl(callbackUrl: String?, observedUrl: String?): String? {
        if (observedUrl != null) syncSameDocumentChallengeUrl(observedUrl)
        return if (observedUrl != null && observedUrl == mainFrameUrl && isChallengeQueryStrip(callbackUrl, observedUrl)) {
            observedUrl
        } else callbackUrl
    }

    private fun currentDocument(): CommittedBrowserDocument? {
        if (!active) return null
        val observed = allowedDocumentUrl(webView?.url) ?: return null
        syncSameDocumentChallengeUrl(observed)
        return committedDocument?.takeIf { observed == it.pageUrl }
    }

    private fun retireDocument() {
        documentEpoch++
        committedDocument = null
        commitVisibleGeneration = null
        finishedGeneration = null
        mainFrameUrl = null
    }

    /** Kept separate from cleanup so an unpersistable browser may remain visible as preview. */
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
        pendingVerifiedPageLoad = true
        sameUrlReload = previousCommittedUrl == normalizedRequest
        retireDocument()
        failedMainFrameUrl = null
        val epoch = documentEpoch
        view.stopLoading()
        verifiedPageNavigation.clear()
        inChallengeTransition = false
        view.post {
            if (!active || webView !== view || documentEpoch != epoch || !current()) return@post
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
        val document = currentDocument() ?: return null
        val pageUrl = document.pageUrl
        val binding = verifiedPageNavigation.bindingFor(pageUrl)
        if (requireRequestBinding && binding == null) return null
        fun current() = webView === view && currentDocument() === document && verifiedPageNavigation.bindingFor(pageUrl) == binding
        val rawResult = evaluateDocument(view, captureBrowserDocumentScript(maxBytes, rawTextDocument, document))
        if (!current() || rawResult == "null") return null
        val observed = evaluateDocument(view, document.probeScript(requireReady = true))
        currentCoroutineContext().ensureActive()
        if (!current() || observed != document.rendererId) return null
        val payload = runCatching { JSONObject(rawResult) }.getOrNull()
            ?: throw VerifiedPageCaptureException(VerifiedPageCaptureFailure.MALFORMED)
        if (payload.optBoolean("oversized")) throw VerifiedPageCaptureException(VerifiedPageCaptureFailure.RESPONSE_LIMIT)
        if (payload.optBoolean("malformed")) throw VerifiedPageCaptureException(VerifiedPageCaptureFailure.MALFORMED)
        val html = payload.opt("text") as? String ?: throw VerifiedPageCaptureException(VerifiedPageCaptureFailure.MALFORMED)
        val type = payload.opt("contentType") as? String ?: throw VerifiedPageCaptureException(VerifiedPageCaptureFailure.MALFORMED)
        val size = html.responseUtf8Size()
        if (html.isBlank() || size < 0L || type != "text/html" && type != "application/json" && type != "text/plain") {
            throw VerifiedPageCaptureException(VerifiedPageCaptureFailure.MALFORMED)
        }
        if (size > maxBytes.toLong()) throw VerifiedPageCaptureException(VerifiedPageCaptureFailure.RESPONSE_LIMIT)
        if (binding != null && !mainFrameFailed) boundCapture = document
        return CapturedVerifiedPage(binding?.requestUrl ?: pageUrl, pageUrl, html, type)
    }

    private suspend fun evaluateDocument(view: WebView, script: String): String {
        var capture: CancellableContinuation<String>? = null
        try {
            return suspendCancellableCoroutine { continuation ->
                capture = continuation
                pendingCaptures.add(continuation)
                view.evaluateJavascript(script) { value -> if (continuation.isActive) continuation.resume(value ?: "null") }
            }
        } finally {
            capture?.let(pendingCaptures::remove)
        }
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
                    boundCapture = null
                    previousRendererId = null
                    favoritePreviewChanged = false
                    if (!ownsGlobalSession && !active && webView == null) return@withLock
                    pendingInitialUrl = null
                    pendingBindVerifiedPage = false
                    val view = webView
                    webView = null
                    active = false
                    retireDocument()
                    failedMainFrameUrl = null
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
                        inChallengeTransition = false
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

    private fun isChallengeTransition(
        view: WebView,
        targetUrl: String,
        failed: Boolean,
        previousUrl: String?,
        activeChallenge: Boolean,
    ): Boolean = !verifiedPageNavigation.isExact && verifiedPageNavigation.matchesTarget(targetUrl) && (
        failed || activeChallenge || hasCloudflareChallengeQuery(targetUrl) ||
            hasCloudflareChallengeQuery(previousUrl) || isChallengeTitle(view.title.orEmpty())
        )

    private fun verifiedSessionsFor(initial: Uri): List<Pair<HttpsOrigin, VerifiedBrowserSession>> {
        return runCatching {
            val initialOrigin = requireNotNull(originOf(initial))
            val sessions = VerifiedBrowserSessionStore(credentials)
            val credentialCanonical = credentialOrigins.mapTo(linkedSetOf()) { it.canonical }
            val eligible = allowedOrigins.filter { it.canonical in credentialCanonical }.distinctBy { it.canonical }.mapNotNull { origin ->
                sessions.getEffectiveSession(SourceCredentialPartition(sourceId, origin))
                    ?.takeIf { (!requireCookieMetadata && restoreIncompleteSession) || it.cookieInfo != null }
                    ?.let { origin to it }
            }
            val agent = (eligible.firstOrNull { it.first.canonical == initialOrigin.canonical } ?: eligible.firstOrNull())?.second?.userAgent
            eligible.filter { it.second.userAgent == agent }
        }.getOrDefault(emptyList())
    }

    private fun dispatchPendingLoad(view: WebView) {
        val url = pendingInitialUrl ?: return
        val bind = pendingBindVerifiedPage
        pendingInitialUrl = null
        pendingBindVerifiedPage = false
        val epoch = documentEpoch
        view.post {
            if (!active || webView !== view || documentEpoch != epoch) return@post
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
        const val MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024

        fun isCookieMetadataSupported(): Boolean = cookieMetadataSupported()

        internal suspend fun <T> withBrowserCleanup(block: suspend () -> T): T {
            val owner = Any()
            GLOBAL_SESSION.lock(owner)
            try { return withContext(Dispatchers.Main.immediate) { block() } }
            finally { GLOBAL_SESSION.unlock(owner) }
        }

        internal suspend fun <T> withIdleBrowser(block: suspend () -> T): T? {
            val owner = Any()
            if (!GLOBAL_SESSION.tryLock(owner)) return null
            try {
                return block()
            } finally {
                GLOBAL_SESSION.unlock(owner)
            }
        }
    }
}
