/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.webkit.WebView
import android.os.SystemClock
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.ui.components.PAGINATION_JUMP_THRESHOLD
import org.tsuyomi.core.ui.components.StateView
import org.tsuyomi.core.ui.components.TsuyomiStateKind
import org.tsuyomi.core.ui.components.TsuyomiVerificationToolbar
import org.tsuyomi.core.ui.components.TsuyomiVerificationAction
import org.tsuyomi.core.ui.components.TsuyomiTonalIconButton
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.core.webview.ControlledWebLoginSession
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

private enum class VerifiedPageFailure {
    NONE,
    UNBOUND,
    REJECTED,
}

private enum class VerificationRouteFailure {
    NOT_AUTHORIZED,
    START_FAILED,
    BOOK_HANDOFF_FAILED,
    COOKIE_METADATA_UNSUPPORTED,
    COOKIE_METADATA_INCOMPLETE,
}


@Composable
fun ManualVerificationRoute(
    packageInfo: VerifiedHxpPackage,
    onCompleted: suspend (suspend () -> Unit) -> Boolean,
    onCancel: () -> Unit,
    onVerifiedPageCompleted: suspend () -> Unit,
    modifier: Modifier = Modifier,
    verifiedPageRequestUrl: String? = null,
    verifiedPageRequestResolved: Boolean = true,
    requireExactRequest: Boolean = false,
    automaticRenewal: Boolean = false,
    requireCookieMetadata: Boolean = false,
    cookieMetadataOwnerCurrent: () -> Boolean = { true },
    onAutomaticRenewalAborted: () -> Unit = {},
    classifyRenewalPage: (suspend (CapturedVerifiedPage) -> Boolean)? = null,
    admitRequestedPage: (suspend () -> String?)? = null,
    onUseVerifiedPage: (suspend (CapturedVerifiedPage) -> VerifiedPageUseResult)? = null,
    verifiedPageOpenLabel: String? = null,
    verifiedPageUnboundMessage: String? = null,
    onRecognizeBookUrl: (suspend (String) -> Boolean)? = null,
    onOpenNativeBook: (suspend (String, () -> Boolean, suspend () -> Unit) -> Boolean)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var webView by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf<WebView?>(null) }
    var failure by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf<VerificationRouteFailure?>(null) }
    var blockedNavigation by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf(false) }
    var snapshotWorking by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf(false) }
    var snapshotFailure by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf(VerifiedPageFailure.NONE) }
    var snapshotDiagnostic by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf<SourceDiagnostic?>(null) }
    var verificationWork by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf<Job?>(null) }
    val origins = packageInfo.manifest.capabilities.webLogin.origins
    var automaticAborted by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf(false) }
    val abortAutomaticRenewalCurrent by rememberUpdatedState(onAutomaticRenewalAborted)
    val abortAutomaticRenewal = {
        if (automaticRenewal && !automaticAborted) {
            automaticAborted = true
            abortAutomaticRenewalCurrent()
        }
    }
    val session = remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint, requireCookieMetadata) {
        ControlledWebLoginSession(
            context = context,
            sourceId = packageInfo.manifest.sourceId.value,
            allowedOrigins = origins,
            credentials = SourceCredentialStore(context),
            onBlockedNavigation = { blockedNavigation = true; abortAutomaticRenewal() },
            requireCookieMetadata = requireCookieMetadata,
            onRenderProcessGone = {
                webView = null
                failure = VerificationRouteFailure.START_FAILED
                abortAutomaticRenewal()
                verificationWork?.cancel()
            },
        )
    }
    var currentBookUrl by remember(session) { mutableStateOf<String?>(null) }
    var recognizedBookUrl by remember(session) { mutableStateOf<String?>(null) }
    var bookWorking by remember(session) { mutableStateOf(false) }
    var bookFailure by remember(session) { mutableStateOf(false) }
    var leaving by remember(session) { mutableStateOf(false) }
    var bookUrlRevision by remember(session) { mutableStateOf(0L) }
    var browserFinished by remember(session) { mutableStateOf(false) }
    var automaticCompleted by remember(session) { mutableStateOf(false) }
    val classifyRenewalPageCurrent by rememberUpdatedState(classifyRenewalPage)
    val recognizeBookUrl by rememberUpdatedState(onRecognizeBookUrl)
    val admitRequestedPageCurrent by rememberUpdatedState(admitRequestedPage)
    val cookieMetadataOwnerCurrentValue by rememberUpdatedState(cookieMetadataOwnerCurrent)
    LaunchedEffect(session, currentBookUrl) {
        recognizedBookUrl = null
        bookFailure = false
        val url = currentBookUrl ?: return@LaunchedEffect
        try {
            if (!leaving && recognizeBookUrl?.invoke(url) == true && currentBookUrl == url) recognizedBookUrl = url
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Unsupported or retired source owners offer no native book action.
        }
    }
    val homepageUrl = packageInfo.manifest.homepage
        ?.takeIf { homepage -> origins.any { homepage.startsWith(it.canonical) } }
        ?: origins.firstOrNull()?.canonical
    val requestUrl = verifiedPageRequestUrl?.takeIf { url ->
        origins.any { url.startsWith(it.canonical) }
    }
    val initialUrl = if (requireExactRequest) requestUrl else requestUrl ?: homepageUrl
    val effectiveVerifiedPageOpenLabel = verifiedPageOpenLabel
        ?: stringResource(R.string.verification_open_requested_page)
    val effectiveVerifiedPageUnboundMessage = verifiedPageUnboundMessage
        ?: stringResource(R.string.verification_snapshot_unbound)

    LaunchedEffect(session, initialUrl, requestUrl, verifiedPageRequestResolved) {
        if (!verifiedPageRequestResolved) return@LaunchedEffect
        // A remaining native step may pause with a new GET while this controller stays open.
        // Only the explicit requested-page action navigates that existing WebView.
        if (webView != null || failure != null || browserFinished || leaving) return@LaunchedEffect
        if (!packageInfo.manifest.capabilities.webLogin.enabled || initialUrl == null) {
            failure = VerificationRouteFailure.NOT_AUTHORIZED
        } else {
            try {
                if (requireCookieMetadata && !cookieMetadataOwnerCurrentValue()) {
                    failure = VerificationRouteFailure.NOT_AUTHORIZED
                    return@LaunchedEffect
                }
                if (requireExactRequest && admitRequestedPageCurrent?.invoke() != initialUrl) {
                    failure = VerificationRouteFailure.NOT_AUTHORIZED
                    return@LaunchedEffect
                }
                webView = session.open(initialUrl, bindAsVerifiedPage = requestUrl != null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: org.tsuyomi.core.webview.CookieMetadataCompletionException) {
                failure = when (error.reason) {
                    org.tsuyomi.core.webview.CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER -> VerificationRouteFailure.COOKIE_METADATA_UNSUPPORTED
                    org.tsuyomi.core.webview.CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE -> VerificationRouteFailure.COOKIE_METADATA_INCOMPLETE
                }
            } catch (_: Throwable) {
                failure = VerificationRouteFailure.START_FAILED
            }
        }
    }
    LaunchedEffect(session, webView, automaticRenewal, automaticAborted, lifecycle) {
        if (!automaticRenewal || automaticAborted || !requireExactRequest || webView == null) return@LaunchedEffect
        var finishing = false
        try {
            withTimeoutOrNull(20_000L) {
                var passingGeneration: Long? = null
                var firstPassingAt = 0L
                while (!leaving && !blockedNavigation && failure == null && !automaticAborted) {
                    val generation = session.renewalGeneration()
                    if (generation != null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        val now = SystemClock.elapsedRealtime()
                        if (generation != passingGeneration || now - firstPassingAt >= 1_000L) {
                            val snapshot = session.captureCurrentPage(
                                packageInfo.manifest.capabilities.network.maxResponseBytes.coerceAtMost(MAX_VERIFIED_PAGE_BYTES),
                                rawTextDocument = true,
                            )
                            if (snapshot.requestUrl != verifiedPageRequestUrl || snapshot.pageUrl != verifiedPageRequestUrl ||
                                session.renewalGeneration() != generation || classifyRenewalPageCurrent?.invoke(snapshot) != true) break
                            if (session.renewalGeneration() != generation || automaticAborted ||
                                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) break
                            if (generation != passingGeneration) {
                                passingGeneration = generation
                                firstPassingAt = SystemClock.elapsedRealtime()
                            } else {
                                if (admitRequestedPageCurrent?.invoke() != verifiedPageRequestUrl || leaving || automaticAborted ||
                                    blockedNavigation || session.renewalGeneration() != generation ||
                                    !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) break
                                leaving = true
                                finishing = true
                                return@withTimeoutOrNull
                            }
                        }
                    } else passingGeneration = null
                    delay(500L)
                }
            }
            if (finishing) {
                val completed = onCompleted {
                    try {
                        session.automaticFinish()
                        // Set before navigation/disposal, preserving renewal retry ownership.
                        automaticCompleted = true
                    } finally { browserFinished = true }
                }
                if (!completed) automaticCompleted = false
            }
        } catch (cancelled: CancellationException) {
            automaticCompleted = false
            currentCoroutineContext().ensureActive()
        } catch (_: Exception) {
            automaticCompleted = false
            // A failed or unavailable signed classifier leaves the existing manual browser unchanged.
        } finally {
            if (!automaticCompleted) {
                abortAutomaticRenewal()
                if (finishing) {
                    webView = null
                    failure = VerificationRouteFailure.START_FAILED
                    leaving = false
                }
            }
        }
    }
    LaunchedEffect(failure, blockedNavigation) {
        if (failure != null || blockedNavigation) abortAutomaticRenewal()
    }
    DisposableEffect(session, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY ->
                    if (!automaticCompleted) abortAutomaticRenewal()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (!automaticCompleted) abortAutomaticRenewal()
            leaving = true
            session.dispose()
        }
    }

    val routeModifier = if (!automaticRenewal) modifier else modifier
        .onPreviewKeyEvent { abortAutomaticRenewal(); false }
        .pointerInput(session) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent(PointerEventPass.Initial)
                    abortAutomaticRenewal()
                }
            }
        }
    when {
        failure != null -> StateView(
            kind = TsuyomiStateKind.ERROR,
            title = stringResource(
                when (requireNotNull(failure)) {
                    VerificationRouteFailure.NOT_AUTHORIZED -> R.string.verification_unavailable
                    VerificationRouteFailure.START_FAILED -> R.string.verification_start_failed
                    VerificationRouteFailure.BOOK_HANDOFF_FAILED -> R.string.verification_book_failed
                    VerificationRouteFailure.COOKIE_METADATA_UNSUPPORTED,
                    VerificationRouteFailure.COOKIE_METADATA_INCOMPLETE -> R.string.cookie_metadata_title
                },
            ),
            message = when (failure) {
                VerificationRouteFailure.COOKIE_METADATA_UNSUPPORTED -> stringResource(R.string.cookie_metadata_provider_unsupported)
                VerificationRouteFailure.COOKIE_METADATA_INCOMPLETE -> stringResource(R.string.cookie_metadata_incomplete)
                else -> null
            },
            actionLabel = stringResource(R.string.verification_back),
            onAction = onCancel,
            modifier = routeModifier,
        )
        webView == null -> StateView(
            kind = TsuyomiStateKind.LOADING,
            title = stringResource(if (bookWorking) R.string.verification_book_working else R.string.verification_loading),
            actionLabel = if (bookWorking) stringResource(R.string.verification_cancel_action) else null,
            onAction = if (bookWorking) ({ leaving = true; onCancel() }) else null,
            modifier = routeModifier,
        )
        else -> VerificationContent(
            sourceName = packageInfo.manifest.displayName,
            webView = requireNotNull(webView),
            onUserInteraction = abortAutomaticRenewal,
            blockedNavigation = blockedNavigation,
            onCurrentUrlChanged = { url ->
                if (currentBookUrl != url) bookUrlRevision++
                currentBookUrl = url
            },
            bookWorking = bookWorking,
            bookFailure = bookFailure,
            onOpenNativeBook = recognizedBookUrl?.takeIf { it == currentBookUrl && !leaving }?.let { url ->
                onOpenNativeBook?.let { openBook ->
                    {
                        scope.launch(Dispatchers.Main.immediate) {
                            if (bookWorking || snapshotWorking || leaving || failure != null) return@launch
                            verificationWork = currentCoroutineContext()[Job]
                            bookWorking = true
                            bookFailure = false
                            val revision = bookUrlRevision
                            try {
                                val current = {
                                    !leaving && failure == null && bookUrlRevision == revision &&
                                        (browserFinished || (currentBookUrl == url && webView?.url == url && webView?.progress == 100))
                                }
                                val accepted = current() && openBook(url, current) {
                                    try {
                                        session.finish()
                                    } finally {
                                        browserFinished = true
                                        webView = null
                                    }
                                }
                                if (!accepted) {
                                    bookFailure = true
                                    if (browserFinished) failure = VerificationRouteFailure.BOOK_HANDOFF_FAILED
                                }
                            } catch (cancelled: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                bookFailure = true
                                if (browserFinished) failure = VerificationRouteFailure.BOOK_HANDOFF_FAILED
                            } catch (_: Exception) {
                                bookFailure = true
                                if (browserFinished) failure = VerificationRouteFailure.BOOK_HANDOFF_FAILED
                            } finally {
                                bookWorking = false
                            }
                        }
                    }
                }
            },
            snapshotActionAvailable = onUseVerifiedPage != null,
            snapshotWorking = snapshotWorking,
            snapshotFailure = snapshotFailure,
            snapshotDiagnostic = snapshotDiagnostic,
            verifiedPageOpenLabel = effectiveVerifiedPageOpenLabel,
            verifiedPageUnboundMessage = effectiveVerifiedPageUnboundMessage,
            onOpenRequestedPage = verifiedPageRequestUrl?.let { requestUrl ->
                {
                    abortAutomaticRenewal()
                    scope.launch(Dispatchers.Main.immediate) {
                        if (leaving || bookWorking || snapshotWorking || failure != null) return@launch
                        snapshotFailure = VerifiedPageFailure.NONE
                        snapshotDiagnostic = null
                        try {
                            if (requireExactRequest && admitRequestedPageCurrent?.invoke() != requestUrl) {
                                snapshotFailure = VerifiedPageFailure.UNBOUND
                            } else session.openVerifiedPage(requestUrl)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { snapshotFailure = VerifiedPageFailure.UNBOUND }
                    }
                }
            },
            onUseCurrentPage = onUseVerifiedPage?.let { useVerifiedPage ->
                {
                    scope.launch(Dispatchers.Main.immediate) {
                        if (bookWorking || snapshotWorking || leaving || failure != null) return@launch
                        verificationWork = currentCoroutineContext()[Job]
                        snapshotWorking = true
                        snapshotFailure = VerifiedPageFailure.NONE
                        snapshotDiagnostic = null
                        try {
                            val accepted = try {
                                val snapshot = session.captureCurrentPage(
                                    packageInfo.manifest.capabilities.network.maxResponseBytes
                                        .coerceAtMost(MAX_VERIFIED_PAGE_BYTES),
                                )
                                if (snapshot.requestUrl != verifiedPageRequestUrl) {
                                    snapshotFailure = VerifiedPageFailure.UNBOUND
                                    false
                                } else {
                                    val result = useVerifiedPage(snapshot)
                                    snapshotDiagnostic = result.diagnostic
                                    if (!result.accepted) snapshotFailure = VerifiedPageFailure.REJECTED
                                    result.accepted
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Throwable) {
                                snapshotFailure = VerifiedPageFailure.UNBOUND
                                false
                            }
                            if (accepted) {
                                leaving = true
                                try {
                                    session.finish()
                                } catch (cancelled: CancellationException) {
                                    browserFinished = true
                                    webView = null
                                    throw cancelled
                                } catch (error: org.tsuyomi.core.webview.CookieMetadataCompletionException) {
                                    browserFinished = true
                                    webView = null
                                    leaving = false
                                    failure = when (error.reason) {
                                        org.tsuyomi.core.webview.CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER -> VerificationRouteFailure.COOKIE_METADATA_UNSUPPORTED
                                        org.tsuyomi.core.webview.CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE -> VerificationRouteFailure.COOKIE_METADATA_INCOMPLETE
                                    }
                                    return@launch
                                } catch (_: Exception) {
                                    failure = VerificationRouteFailure.START_FAILED
                                    leaving = false
                                    return@launch
                                }
                                onVerifiedPageCompleted()
                            } else if (snapshotFailure == VerifiedPageFailure.NONE) {
                                snapshotFailure = VerifiedPageFailure.REJECTED
                            }
                        } finally {
                            snapshotWorking = false
                        }
                    }
                }
            },
            onCancel = { abortAutomaticRenewal(); leaving = true; scope.launch(Dispatchers.Main.immediate) { session.cancel(); onCancel() } },
            onComplete = {
                abortAutomaticRenewal()
                if (!leaving && !bookWorking && !snapshotWorking && failure == null) {
                    leaving = true
                    scope.launch(Dispatchers.Main.immediate) {
                        verificationWork = currentCoroutineContext()[Job]
                        try {
                            if (requireCookieMetadata && !cookieMetadataOwnerCurrentValue() ||
                                requireExactRequest && admitRequestedPageCurrent?.invoke() != verifiedPageRequestUrl) {
                                failure = VerificationRouteFailure.NOT_AUTHORIZED
                                leaving = false
                            } else {
                                val completed = onCompleted {
                                    try { session.finish() }
                                    finally { browserFinished = true; webView = null }
                                }
                                if (!completed) {
                                    failure = VerificationRouteFailure.NOT_AUTHORIZED
                                    leaving = false
                                }
                            }
                        } catch (error: org.tsuyomi.core.webview.CookieMetadataCompletionException) {
                            browserFinished = true
                            webView = null
                            leaving = false
                            failure = when (error.reason) {
                                org.tsuyomi.core.webview.CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER -> VerificationRouteFailure.COOKIE_METADATA_UNSUPPORTED
                                org.tsuyomi.core.webview.CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE -> VerificationRouteFailure.COOKIE_METADATA_INCOMPLETE
                            }
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            failure = VerificationRouteFailure.START_FAILED
                            leaving = false
                        } catch (_: Exception) {
                            failure = VerificationRouteFailure.START_FAILED
                            leaving = false
                        }
                    }
                }
            },
            modifier = routeModifier,
        )
    }
}

@Composable
private fun VerificationContent(
    sourceName: String,
    webView: WebView,
    blockedNavigation: Boolean,
    onCurrentUrlChanged: (String?) -> Unit,
    bookWorking: Boolean,
    bookFailure: Boolean,
    onOpenNativeBook: (() -> Unit)?,
    snapshotActionAvailable: Boolean,
    snapshotWorking: Boolean,
    snapshotFailure: VerifiedPageFailure,
    snapshotDiagnostic: SourceDiagnostic?,
    verifiedPageOpenLabel: String,
    verifiedPageUnboundMessage: String,
    onOpenRequestedPage: (() -> Unit)?,
    onUseCurrentPage: (() -> Unit)?,
    onCancel: () -> Unit,
    onUserInteraction: () -> Unit,
    onComplete: () -> Unit,
    modifier: Modifier,
) {
    BackHandler {
        onUserInteraction()
        onCurrentUrlChanged(null)
        if (webView.canGoBack()) webView.goBack() else onCancel()
    }

    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    var canGoPrevious by remember(webView) { mutableStateOf(false) }
    var canGoNext by remember(webView) { mutableStateOf(false) }
    var showPageEndpoints by remember(webView) { mutableStateOf(false) }
    val currentUrlChanged by rememberUpdatedState(onCurrentUrlChanged)
    DisposableEffect(webView, eInk) {
        val observer = webView.viewTreeObserver
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (!webView.isAttachedToWindow) return@OnPreDrawListener true
            currentUrlChanged(webView.url?.takeIf { webView.progress == 100 })
            if (eInk) {
                canGoPrevious = webView.canScrollVertically(-1)
                canGoNext = webView.canScrollVertically(1)
                // WebView owns native page geometry; this does not inspect or rewrite the DOM.
                @Suppress("DEPRECATION")
                val renderedHeight = webView.contentHeight * webView.scale
                val viewportHeight = webView.height - webView.paddingTop - webView.paddingBottom
                showPageEndpoints = viewportHeight > 0 &&
                    renderedHeight > viewportHeight.toFloat() * PAGINATION_JUMP_THRESHOLD
            }
            true
        }
        observer.addOnPreDrawListener(listener)
        onDispose { if (observer.isAlive) observer.removeOnPreDrawListener(listener) }
    }

    Column(
        modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
    ) {
        // Trusted host identity owns measured space, never a website control's hit area.
        Surface(
            modifier = Modifier
                .align(Alignment.End)
                .padding(top = TsuyomiSpacing.Sm, end = TsuyomiSpacing.Md, bottom = TsuyomiSpacing.Sm)
                .testTag("verification-host-identity"),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = if (eInk) 0.dp else 2.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm),
                horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = TsuyomiIcons.Verify,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.verification_host_identity, sourceName),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }

        Box(Modifier.fillMaxWidth().weight(1f)) {
            TsuyomiVerificationToolbar(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    .padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm)
                    .widthIn(max = VerificationToolbarMaxWidth)
                    .testTag("verification-action-dock")
                    .zIndex(2f),
            ) {
                TsuyomiTonalIconButton(
                    imageVector = TsuyomiIcons.Close,
                    contentDescription = stringResource(if (eInk) R.string.verification_cancel else R.string.verification_cancel_action),
                    onClick = onCancel,
                )
                if (eInk && (canGoPrevious || canGoNext)) {
                    if (showPageEndpoints) {
                        TsuyomiTonalIconButton(
                            imageVector = TsuyomiIcons.ToTop,
                            contentDescription = stringResource(org.tsuyomi.core.ui.R.string.coreui_pagination_first),
                            onClick = { onUserInteraction(); webView.pageUp(true) },
                            enabled = canGoPrevious,
                        )
                    }
                    TsuyomiTonalIconButton(
                        imageVector = TsuyomiIcons.ToTop,
                        contentDescription = stringResource(org.tsuyomi.core.ui.R.string.coreui_pagination_previous),
                        onClick = { onUserInteraction(); webView.pageUp(false) },
                        enabled = canGoPrevious,
                    )
                    TsuyomiTonalIconButton(
                        imageVector = TsuyomiIcons.ToBottom,
                        contentDescription = stringResource(org.tsuyomi.core.ui.R.string.coreui_pagination_next),
                        onClick = { onUserInteraction(); webView.pageDown(false) },
                        enabled = canGoNext,
                    )
                    if (showPageEndpoints) {
                        TsuyomiTonalIconButton(
                            imageVector = TsuyomiIcons.ToBottom,
                            contentDescription = stringResource(org.tsuyomi.core.ui.R.string.coreui_pagination_last),
                            onClick = { onUserInteraction(); webView.pageDown(true) },
                            enabled = canGoNext,
                        )
                    }
                }
                if (onOpenNativeBook != null) {
                    TsuyomiTonalIconButton(
                        imageVector = TsuyomiIcons.Shelf,
                        contentDescription = stringResource(R.string.verification_open_native_book),
                        onClick = onOpenNativeBook,
                        enabled = !snapshotWorking && !bookWorking,
                    )
                }
                if (onOpenRequestedPage != null) {
                    TsuyomiTonalIconButton(
                        imageVector = TsuyomiIcons.Refresh,
                        contentDescription = verifiedPageOpenLabel,
                        onClick = onOpenRequestedPage,
                        enabled = !snapshotWorking && !bookWorking,
                    )
                }
                if (onUseCurrentPage != null) {
                    TsuyomiVerificationAction(
                        text = stringResource(R.string.verification_use_current_page),
                        onClick = onUseCurrentPage,
                        enabled = !bookWorking,
                        working = snapshotWorking,
                        workingText = stringResource(R.string.verification_snapshot_working),
                        modifier = Modifier.testTag("verification-use-current-page"),
                    )
                }
                TsuyomiVerificationAction(
                    text = stringResource(if (eInk) R.string.verification_done else R.string.verification_complete_action),
                    onClick = onComplete,
                    enabled = !snapshotWorking && !bookWorking,
                    tonal = snapshotActionAvailable,
                )
            }

            AndroidView(
                factory = {
                    webView.apply {
                        // WebView uses native LayoutParams, not Compose's measured bounds, for CSS vh.
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    .testTag("verification-webview"),
            )

            if (blockedNavigation || snapshotFailure != VerifiedPageFailure.NONE || bookFailure || bookWorking) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            start = TsuyomiSpacing.Md,
                            end = TsuyomiSpacing.Md,
                            top = VerificationFeedbackTopOffset,
                        )
                        .widthIn(max = VerificationFeedbackMaxWidth)
                        .testTag("verification-feedback")
                        .zIndex(2f),
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.medium,
                    shadowElevation = if (eInk) 0.dp else 2.dp,
                ) {
                    Column(Modifier.padding(TsuyomiSpacing.Md)) {
                        if (bookWorking || bookFailure) {
                            Text(
                                text = stringResource(if (bookWorking) R.string.verification_book_working else R.string.verification_book_failed),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (blockedNavigation) {
                            Text(
                                text = stringResource(R.string.verification_navigation_blocked),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (snapshotFailure != VerifiedPageFailure.NONE) {
                            Text(
                                text = when (snapshotFailure) {
                                    VerifiedPageFailure.UNBOUND -> verifiedPageUnboundMessage
                                    VerifiedPageFailure.REJECTED -> stringResource(R.string.verification_snapshot_rejected)
                                    VerifiedPageFailure.NONE -> error("Snapshot failure is absent")
                                },
                                modifier = Modifier.padding(top = if (blockedNavigation) TsuyomiSpacing.Sm else 0.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (snapshotDiagnostic != null) {
                                Text(
                                    text = stringResource(
                                        R.string.verification_snapshot_diagnostic,
                                        snapshotDiagnostic.stage,
                                        snapshotDiagnostic.safeCode,
                                    ),
                                    modifier = Modifier.padding(top = TsuyomiSpacing.Sm),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}


private val VerificationToolbarMaxWidth = 560.dp
private val VerificationFeedbackMaxWidth = 560.dp
private val VerificationFeedbackTopOffset = 56.dp

private const val MAX_VERIFIED_PAGE_BYTES = 2 * 1024 * 1024
