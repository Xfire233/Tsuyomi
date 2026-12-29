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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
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
import org.tsuyomi.core.webview.CookieMetadataCompletionFailure
import org.tsuyomi.core.webview.VerifiedPageCaptureException
import org.tsuyomi.core.webview.VerifiedPageCaptureFailure
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.SourceFailureCodeV1
import org.tsuyomi.source.extensionmanager.SourceProjectionException
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

private enum class VerifiedPageFailure {
    NONE,
    NOT_READY,
    UNBOUND,
    WRONG_TARGET,
    SIGN_IN_REQUIRED,
    VERIFICATION_REQUIRED,
    RESPONSE_LIMIT,
    REJECTED,
}

private fun VerifiedPageCaptureException.feedback(): VerifiedPageFailure = when (reason) {
    VerifiedPageCaptureFailure.RESPONSE_LIMIT -> VerifiedPageFailure.RESPONSE_LIMIT
    VerifiedPageCaptureFailure.MALFORMED -> VerifiedPageFailure.REJECTED
}

private fun SourceDiagnostic?.verifiedPageRejection(): VerifiedPageFailure = when (this?.safeCode) {
    "session-required", "login-required", "session-expired" -> VerifiedPageFailure.SIGN_IN_REQUIRED
    "verification-required" -> VerifiedPageFailure.VERIFICATION_REQUIRED
    "response_limit" -> VerifiedPageFailure.RESPONSE_LIMIT
    "wrong-book-identity", "wrong-chapter-identity" -> VerifiedPageFailure.WRONG_TARGET
    // Search reports both an unrecognized page and its explicit parse-error as wrong-page.
    "wrong-page" -> if (this.stage == "search-v1-classify") VerifiedPageFailure.REJECTED else VerifiedPageFailure.WRONG_TARGET
    else -> VerifiedPageFailure.REJECTED
}

private enum class VerificationRouteFailure {
    NOT_AUTHORIZED,
    START_FAILED,
    BOOK_HANDOFF_FAILED,
    COOKIE_METADATA_UNSUPPORTED,
    COOKIE_METADATA_INCOMPLETE,
}

// The debug instrumentation fixture can intercept the first load before the view is attached.
internal var verificationFixtureOnWebViewCreated: ((WebView) -> Unit)? = null

@Composable
fun ManualVerificationRoute(
    packageInfo: VerifiedHxpPackage,
    credentialOwnerCurrent: () -> Boolean,
    onCompleted: suspend (renewal: Boolean, saveSession: suspend () -> Unit) -> Boolean,
    onCancel: () -> Unit,
    onVerifiedPageCompleted: suspend (explicitPageReturn: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    verifiedPageRequestUrl: String? = null,
    verifiedPageRequestResolved: Boolean = true,
    requireExactRequest: Boolean = false,
    automaticRenewal: Boolean = false,
    requireCookieMetadata: Boolean = false,
    readPreview: Boolean = false,
    onSaveFavoritePreview: (suspend (String, () -> Boolean) -> Boolean)? = null,
    onAutomaticRenewalAborted: () -> Unit = {},
    classifyRenewalPage: (suspend (CapturedVerifiedPage) -> Boolean)? = null,
    classifyForegroundPage: (suspend (CapturedVerifiedPage) -> Boolean)? = null,
    admitRequestedPage: (suspend () -> String?)? = null,
    previewRequestCurrent: ((String) -> Boolean)? = null,
    onUseVerifiedPage: (suspend (CapturedVerifiedPage, foregroundCurrent: (() -> Boolean)?) -> VerifiedPageUseResult)? = null,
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
    var foregroundPageAborted by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf(false) }
    val onUserInteraction = {
        foregroundPageAborted = true
        abortAutomaticRenewal()
    }
    val credentialOwnerCurrentValue by rememberUpdatedState(credentialOwnerCurrent)
    var cleanSignIn by remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) { mutableStateOf(false) }
    val credentials = remember(context) {
        (context.applicationContext as? TsuyomiApplication)?.sourceCredentials ?: SourceCredentialStore(context)
    }
    val completion = remember(packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint, cleanSignIn) {
        InteractiveCredentialCompletion(context, packageInfo, credentials)
    }
    val session = remember(completion, requireCookieMetadata, readPreview) {
        ControlledWebLoginSession(
            context = context,
            sourceId = packageInfo.manifest.sourceId.value,
            allowedOrigins = origins,
            credentials = credentials,
            onBlockedNavigation = { blockedNavigation = true; onUserInteraction() },
            requireCookieMetadata = requireCookieMetadata,
            restoreIncompleteSession = !readPreview,
            handoverBinding = completion.binding,
            credentialOrigins = packageInfo.manifest.capabilities.cookies.origins,
            restoreSavedCredentials = !cleanSignIn,
            idleBrowser = (context.applicationContext as TsuyomiApplication).verifiedBrowserIdleSlot,
            onRenderProcessGone = {
                webView = null
                failure = VerificationRouteFailure.START_FAILED
                onUserInteraction()
                verificationWork?.cancel()
            },
        )
    }
    var currentBookUrl by remember(session) { mutableStateOf<String?>(null) }
    var recognizedBookUrl by remember(session) { mutableStateOf<String?>(null) }
    var bookWorking by remember(session) { mutableStateOf(false) }
    var bookFailure by remember(session) { mutableStateOf(false) }
    var leaving by remember(session) { mutableStateOf(false) }
    var bookUrlRevision by remember(session) { mutableLongStateOf(0L) }
    var browserFinished by remember(session) { mutableStateOf(false) }
    var automaticCompleted by remember(session) { mutableStateOf(false) }
    var nextPreviewGeneration by remember(session) { mutableStateOf<Long?>(null) }
    var credentialPreview by remember(session) { mutableStateOf<CredentialPreviewOnly?>(null) }
    var previewUrlAtSave by remember(session) { mutableStateOf<String?>(null) }
    var previewGenerationAtSave by remember(session) { mutableStateOf<Long?>(null) }
    var pendingUid by remember(session) { mutableStateOf<String?>(null) }
    var credentialEpoch by remember(session) { mutableLongStateOf(0L) }
    var routeDisposed by remember(session) { mutableStateOf(false) }
    var sessionSeeded by remember(session) { mutableStateOf(false) }
    val requestedPageCurrent by rememberUpdatedState(verifiedPageRequestUrl)
    val classifyRenewalPageCurrent by rememberUpdatedState(classifyRenewalPage)
    val classifyForegroundPageCurrent by rememberUpdatedState(classifyForegroundPage)
    val useVerifiedPageCurrent by rememberUpdatedState(onUseVerifiedPage)
    val verifiedPageCompletedCurrent by rememberUpdatedState(onVerifiedPageCompleted)
    val recognizeBookUrl by rememberUpdatedState(onRecognizeBookUrl)
    val admitRequestedPageCurrent by rememberUpdatedState(admitRequestedPage)
    val previewRequestCurrentValue by rememberUpdatedState(previewRequestCurrent)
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
    val initialUrl = when {
        readPreview || cleanSignIn -> homepageUrl
        requireExactRequest -> requestUrl
        else -> requestUrl ?: homepageUrl
    }
    val effectiveVerifiedPageOpenLabel = verifiedPageOpenLabel
        ?: stringResource(R.string.verification_open_requested_page)
    val effectiveVerifiedPageUnboundMessage = verifiedPageUnboundMessage
        ?: stringResource(R.string.verification_snapshot_wrong_target)

    fun snapshotRouteCurrent() = !leaving && failure == null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    fun credentialCurrent(epoch: Long): Boolean = !routeDisposed && credentialEpoch == epoch &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && webView?.let { it.isShown && it.hasWindowFocus() } == true &&
        credentialOwnerCurrentValue()

    suspend fun saveBrowserCredentials(
        renewal: Boolean = false,
        requireBoundDocument: Boolean = renewal,
        retryUid: String? = null,
    ) {
        val epoch = credentialEpoch
        if (!credentialCurrent(epoch)) throw CancellationException("Verification retired")
        try {
            if (retryUid == null) completion.save(session.captureCredentials(renewal = renewal, requireBoundDocument = requireBoundDocument),
                checkNotNull(session.openedGeneration), session.openedRevisions, renewal) { credentialCurrent(epoch) }
            else completion.retry(retryUid) { credentialCurrent(epoch) }
        } catch (preview: CredentialPreviewOnly) {
            credentialPreview = preview
            previewUrlAtSave = session.currentAllowedUrl() ?: webView?.url
            previewGenerationAtSave = session.documentGeneration()
            throw preview
        } finally {
            pendingUid = completion.pendingGeneration(session.openedGeneration)
        }
        if (!credentialCurrent(epoch)) throw CancellationException("Verification retired")
        try { session.cancel() }
        finally { browserFinished = true; webView = null }
    }
    suspend fun consumePage(
        snapshot: CapturedVerifiedPage,
        useVerifiedPage: suspend (CapturedVerifiedPage, foregroundCurrent: (() -> Boolean)?) -> VerifiedPageUseResult,
        pageCurrent: () -> Boolean,
        foregroundCurrent: (() -> Boolean)? = null,
    ) {
        // `foregroundCurrent` also selects preview/terminal Search mode; explicit legacy recovery
        // still passes null, but must independently fence its document before and after parsing.
        if (!pageCurrent()) return
        if (onSaveFavoritePreview != null && readPreview) session.observeFavoritePreviewSession(snapshot.requestUrl)
        val result = try {
            if (!readPreview && (credentialPreview != null || !session.pageMatchesOpeningCredentials(snapshot))) {
                if (pageCurrent()) snapshotFailure = VerifiedPageFailure.SIGN_IN_REQUIRED
                return
            }
            if (!pageCurrent()) return
            useVerifiedPage(snapshot, foregroundCurrent)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SourceException) {
            if (pageCurrent()) snapshotFailure = when (error.code) {
                SourceErrorCode.SESSION_REQUIRED -> VerifiedPageFailure.SIGN_IN_REQUIRED
                SourceErrorCode.VERIFICATION_REQUIRED -> VerifiedPageFailure.VERIFICATION_REQUIRED
                SourceErrorCode.NETWORK_RESPONSE_TOO_LARGE -> VerifiedPageFailure.RESPONSE_LIMIT
                else -> error.diagnostic.verifiedPageRejection()
            }
            return
        } catch (error: SourceProjectionException) {
            if (pageCurrent()) snapshotFailure = when (error.code) {
                SourceFailureCodeV1.LOGIN_REQUIRED, SourceFailureCodeV1.SESSION_EXPIRED -> VerifiedPageFailure.SIGN_IN_REQUIRED
                SourceFailureCodeV1.VERIFICATION_REQUIRED -> VerifiedPageFailure.VERIFICATION_REQUIRED
                SourceFailureCodeV1.CAPPED -> VerifiedPageFailure.RESPONSE_LIMIT
                else -> VerifiedPageFailure.REJECTED
            }
            return
        } catch (_: Exception) {
            if (pageCurrent()) snapshotFailure = VerifiedPageFailure.REJECTED
            return
        }
        currentCoroutineContext().ensureActive()
        if (!pageCurrent()) return
        if (!result.accepted) {
            snapshotFailure = result.diagnostic.verifiedPageRejection()
            return
        }
        result.nextPreviewUrl?.let { nextUrl ->
            try {
                if (readPreview && admitRequestedPageCurrent?.invoke() == nextUrl && foregroundCurrent?.invoke() == true) {
                    nextPreviewGeneration = checkNotNull(session.documentGeneration()) + 1L
                    session.openVerifiedPage(nextUrl, exact = true) {
                        !leaving && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            previewRequestCurrentValue?.invoke(nextUrl) == true
                    }
                } else snapshotFailure = VerifiedPageFailure.UNBOUND
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { snapshotFailure = VerifiedPageFailure.UNBOUND }
            return
        }
        if (leaving) return
        // snapshotWorking already blocks duplicate actions. Mark leaving only on handoff,
        // so this accepted operation still passes its own publication checks.
        if (readPreview) {
            if (onSaveFavoritePreview != null && result.positivePreview) {
                val url = snapshot.requestUrl
                fun previewOwnerCurrent() = snapshotRouteCurrent() && previewRequestCurrentValue?.invoke(url) == true
                if (!previewOwnerCurrent()) return
                val revision = session.savedFavoritePreviewRevision(url)
                if (revision != null) onSaveFavoritePreview(revision) { previewOwnerCurrent() && pageCurrent() }
            }
            if (!pageCurrent()) return
            leaving = true
            verifiedPageCompletedCurrent(false)
            return
        }
        val explicitPageReturn = foregroundCurrent == null
        if (explicitPageReturn && !cleanSignIn) {
            val openedGen = session.openedGeneration
            if (openedGen != null) {
                val epoch = credentialEpoch
                val capture = try {
                    session.captureCredentials(renewal = sessionSeeded, requireBoundDocument = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (capture != null) {
                    try {
                        completion.persistSameSessionCookiesIfEligible(
                            capture = capture,
                            openedGeneration = openedGen,
                            openedRevisions = session.openedRevisions,
                            renewal = sessionSeeded,
                        ) { credentialCurrent(epoch) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Best-effort same-session cookie refresh never blocks returning an already-parsed page.
                    }
                }
            }
        }
        try {
            session.cancel()
        } catch (_: Exception) {
            if (!leaving) failure = VerificationRouteFailure.START_FAILED
            return
        } finally {
            browserFinished = true
            webView = null
        }
        currentCoroutineContext().ensureActive()
        if (!snapshotRouteCurrent()) {
            if (!leaving) failure = VerificationRouteFailure.START_FAILED
            return
        }
        leaving = true
        verifiedPageCompletedCurrent(explicitPageReturn)
    }

    LaunchedEffect(session, initialUrl, requestUrl, verifiedPageRequestResolved) {
        if (!verifiedPageRequestResolved) return@LaunchedEffect
        // A remaining native step may pause with a new GET while this controller stays open.
        // Only the explicit requested-page action navigates that existing WebView.
        if (webView != null || failure != null || browserFinished || leaving) return@LaunchedEffect
        if (!packageInfo.manifest.capabilities.webLogin.enabled || initialUrl == null) {
            failure = VerificationRouteFailure.NOT_AUTHORIZED
        } else {
            try {
                if (requireExactRequest && !cleanSignIn && admitRequestedPageCurrent?.invoke() != requestUrl) {
                    failure = VerificationRouteFailure.NOT_AUTHORIZED
                    return@LaunchedEffect
                }
                webView = session.open(initialUrl, bindAsVerifiedPage = requestUrl != null && !readPreview && !cleanSignIn).also { view ->
                    pendingUid = completion.pendingGeneration(session.openedGeneration)
                    sessionSeeded = session.hasRestoredCredentials
                    if (session.openedForReverification) credentialPreview = CredentialPreviewOnly()
                    if (BuildConfig.BUILD_TYPE == "debug") verificationFixtureOnWebViewCreated?.invoke(view)
                }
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

    // Observe only the explicit initial opening. Never navigate or try a subsequent document
    // if the first exact page is not already a normal terminal Search result.
    LaunchedEffect(session, webView, lifecycle) {
        val view = webView ?: return@LaunchedEffect
        val request = verifiedPageRequestUrl ?: return@LaunchedEffect
        val classify = classifyForegroundPageCurrent ?: return@LaunchedEffect
        var generation: Long? = null
        fun active() = !foregroundPageAborted && !leaving && !blockedNavigation && failure == null && webView === view
        fun visible() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && view.isShown && view.hasWindowFocus()
        fun current() = active() && visible() && requestedPageCurrent == request &&
            generation != null && session.initialRequestedDocumentGeneration() == generation
        suspend fun capture() = session.captureCurrentPage(
            packageInfo.manifest.capabilities.network.maxResponseBytes.coerceAtMost(MAX_VERIFIED_PAGE_BYTES),
            requireRequestBinding = true,
        )?.takeIf { it.requestUrl == request && it.pageUrl == request && current() }
        val approvedPage = try {
            withTimeoutOrNull(20_000L) {
                while (active() && !snapshotWorking && !bookWorking) {
                    val loadedGeneration = session.initialRequestedDocumentGeneration()
                    if (generation != null && loadedGeneration != generation) return@withTimeoutOrNull null
                    generation = loadedGeneration
                    if (generation != null && visible()) {
                        val first = capture()
                        if (!current()) return@withTimeoutOrNull null
                        if (first != null) {
                            if (!classify(first) || !current()) return@withTimeoutOrNull null
                            delay(1_000L)
                            if (!current()) return@withTimeoutOrNull null
                            val final = capture() ?: return@withTimeoutOrNull null
                            return@withTimeoutOrNull final.takeIf { (final == first || classify(final)) && current() }
                        }
                    }
                    delay(250L)
                }
                null
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (error: VerifiedPageCaptureException) {
            if (current()) snapshotFailure = error.feedback()
            null
        } catch (_: Exception) {
            null
        } ?: return@LaunchedEffect
        if (!current()) return@LaunchedEffect
        val useVerifiedPage = useVerifiedPageCurrent ?: return@LaunchedEffect
        // Hand off on the route scope so clearing webView inside consumePage does not cancel
        // this webView-keyed LaunchedEffect across suspending completion work.
        scope.launch(Dispatchers.Main.immediate) {
            if (!current() || bookWorking || snapshotWorking) return@launch
            verificationWork = currentCoroutineContext()[Job]
            snapshotWorking = true
            try {
                consumePage(approvedPage, useVerifiedPage, pageCurrent = ::current, foregroundCurrent = ::current)
            } finally {
                snapshotWorking = false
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
                                requireRequestBinding = true,
                            )
                            if (snapshot == null || snapshot.requestUrl != verifiedPageRequestUrl || snapshot.pageUrl != verifiedPageRequestUrl ||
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
                val completed = onCompleted(true) {
                    saveBrowserCredentials(renewal = true)
                    // Set before navigation/disposal, preserving renewal retry ownership.
                    automaticCompleted = true
                }
                if (!completed) automaticCompleted = false
            }
        } catch (cancelled: CancellationException) {
            automaticCompleted = false
            currentCoroutineContext().ensureActive()
        } catch (_: CredentialPreviewOnly) {
            finishing = false
            leaving = false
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
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    credentialEpoch++
                    verificationWork?.cancel()
                    foregroundPageAborted = true
                    if (!automaticCompleted) abortAutomaticRenewal()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            routeDisposed = true
            credentialEpoch++
            lifecycle.removeObserver(observer)
            if (!automaticCompleted) abortAutomaticRenewal()
            leaving = true
            session.dispose()
        }
    }

    val routeModifier = if (!automaticRenewal && classifyForegroundPage == null) modifier else modifier
        .onPreviewKeyEvent { onUserInteraction(); false }
        .pointerInput(session, automaticRenewal) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (automaticRenewal || event.type == PointerEventType.Scroll || event.changes.any { it.pressed || it.previousPressed }) {
                        onUserInteraction()
                    }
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
            onUserInteraction = onUserInteraction,
            blockedNavigation = blockedNavigation,
            onCurrentUrlChanged = { url ->
                if (currentBookUrl != url) bookUrlRevision++
                currentBookUrl = url
            },
            bookWorking = bookWorking,
            bookFailure = bookFailure,
            onOpenNativeBook = recognizedBookUrl?.takeIf { it == currentBookUrl && !leaving && credentialPreview == null }?.let { url ->
                onOpenNativeBook?.let { openBook ->
                    {
                        onUserInteraction()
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
                                    if (sessionSeeded) {
                                        // This action passes only a URL to the existing native owner, not the browsing jar.
                                        try { session.cancel() }
                                        finally { browserFinished = true; webView = null }
                                    } else saveBrowserCredentials()
                                }
                                if (!accepted) {
                                    bookFailure = true
                                    if (browserFinished) failure = VerificationRouteFailure.BOOK_HANDOFF_FAILED
                                }
                            } catch (cancelled: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                bookFailure = true
                                if (browserFinished) failure = VerificationRouteFailure.BOOK_HANDOFF_FAILED
                            } catch (_: CredentialPreviewOnly) {
                                bookFailure = false
                            } catch (_: CredentialUidPending) {
                                bookFailure = false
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
            snapshotActionAvailable = onUseVerifiedPage != null && !cleanSignIn,
            snapshotWorking = snapshotWorking,
            snapshotFailure = snapshotFailure,
            verifiedPageOpenLabel = effectiveVerifiedPageOpenLabel,
            verifiedPageUnboundMessage = effectiveVerifiedPageUnboundMessage,
            useCurrentPageLabel = stringResource(if (onSaveFavoritePreview != null) R.string.cookie_favorite_save_preview else R.string.verification_use_current_page),
            onOpenRequestedPage = verifiedPageRequestUrl?.takeUnless { cleanSignIn }?.let { requestUrl ->
                {
                    onUserInteraction()
                    scope.launch(Dispatchers.Main.immediate) {
                        if (leaving || bookWorking || snapshotWorking || failure != null) return@launch
                        snapshotFailure = VerifiedPageFailure.NONE
                        try {
                            if (requireExactRequest && admitRequestedPageCurrent?.invoke() != requestUrl) {
                                snapshotFailure = VerifiedPageFailure.UNBOUND
                            } else if (readPreview) {
                                session.openVerifiedPage(requestUrl, exact = true) {
                                    !leaving && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                        previewRequestCurrentValue?.invoke(requestUrl) == true
                                }
                            } else session.openVerifiedPage(requestUrl)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { snapshotFailure = VerifiedPageFailure.UNBOUND }
                    }
                }
            },
            onUseCurrentPage = onUseVerifiedPage?.takeUnless { cleanSignIn }?.let { useVerifiedPage ->
                {
                    onUserInteraction()
                    scope.launch(Dispatchers.Main.immediate) {
                        if (bookWorking || snapshotWorking || leaving || failure != null) return@launch
                        verificationWork = currentCoroutineContext()[Job]
                        snapshotWorking = true
                        snapshotFailure = VerifiedPageFailure.NONE
                        try {
                            val view = webView ?: return@launch
                            val request = requestedPageCurrent
                            if (request == null) {
                                snapshotFailure = if (verifiedPageRequestResolved) VerifiedPageFailure.UNBOUND else VerifiedPageFailure.NOT_READY
                                return@launch
                            }
                            fun visible() = snapshotRouteCurrent() && webView === view && view.isShown && view.hasWindowFocus() &&
                                (readPreview || requestedPageCurrent == request)
                            if (!visible()) return@launch
                            val generation = session.boundDocumentGeneration(request)
                            fun bindingFailure() = if (session.documentGeneration() != null &&
                                session.boundDocumentGeneration(request) == null) {
                                VerifiedPageFailure.WRONG_TARGET
                            } else VerifiedPageFailure.NOT_READY
                            if (generation == null) {
                                snapshotFailure = bindingFailure()
                                return@launch
                            }
                            // The preview owner advances its admitted request before this document
                            // can be handed off to the next one. Fence that request separately.
                            fun previewAdmitted() = !readPreview ||
                                (nextPreviewGeneration == null || nextPreviewGeneration == generation) &&
                                previewRequestCurrentValue?.invoke(request) == true
                            if (!previewAdmitted()) {
                                snapshotFailure = VerifiedPageFailure.UNBOUND
                                return@launch
                            }
                            fun current() = visible() && session.boundDocumentGeneration(request) == generation
                            val snapshot = try {
                                session.captureCurrentPage(
                                    packageInfo.manifest.capabilities.network.maxResponseBytes
                                        .coerceAtMost(MAX_VERIFIED_PAGE_BYTES),
                                    requireRequestBinding = true,
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: VerifiedPageCaptureException) {
                                if (current()) snapshotFailure = error.feedback()
                                return@launch
                            } catch (_: Exception) {
                                if (current()) snapshotFailure = VerifiedPageFailure.REJECTED
                                return@launch
                            }
                            when {
                                !visible() -> Unit
                                !current() || snapshot == null -> snapshotFailure = bindingFailure()
                                snapshot.requestUrl != request || requireExactRequest && snapshot.pageUrl != request ->
                                    snapshotFailure = VerifiedPageFailure.WRONG_TARGET
                                !previewAdmitted() -> snapshotFailure = VerifiedPageFailure.UNBOUND
                                else -> consumePage(
                                    snapshot, useVerifiedPage, pageCurrent = ::current,
                                    foregroundCurrent = if (readPreview) ::current else null,
                                )
                            }
                        } finally {
                            snapshotWorking = false
                        }
                    }
                }
            },
            onCancel = {
                onUserInteraction()
                credentialEpoch++
                verificationWork?.cancel()
                leaving = true
                scope.launch(Dispatchers.Main.immediate) { session.cancel(); onCancel() }
            },
            credentialPreviewMessage = credentialPreview?.let { preview ->
                stringResource(when (preview.metadataFailure) {
                    CookieMetadataCompletionFailure.UNSUPPORTED_PROVIDER -> R.string.cookie_metadata_provider_unsupported
                    CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE -> R.string.verification_cookie_preview_metadata
                    null -> R.string.verification_cookie_preview_only
                })
            },
            pendingUid = pendingUid != null,
            completing = leaving,
            onRetryUid = pendingUid?.takeUnless { readPreview }?.let { generation ->
                {
                    onUserInteraction()
                    if (!leaving && !bookWorking && !snapshotWorking && failure == null) {
                        leaving = true
                        scope.launch(Dispatchers.Main.immediate) {
                            verificationWork = currentCoroutineContext()[Job]
                            try {
                                if (!onCompleted(false) { saveBrowserCredentials(retryUid = generation) }) {
                                    failure = VerificationRouteFailure.NOT_AUTHORIZED
                                }
                            } catch (_: CredentialUidPending) {
                                // The authenticated pending generation remains available for retry.
                            } catch (cancelled: CancellationException) {
                                currentCoroutineContext().ensureActive()
                            } catch (_: Exception) {
                                failure = VerificationRouteFailure.START_FAILED
                            } finally { leaving = false }
                        }
                    }
                }
            },
            completionLabel = stringResource(when {
                LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK -> R.string.verification_done
                else -> R.string.verification_complete_action
            }),
            onStartNewSignIn = if (readPreview || !sessionSeeded || cleanSignIn) null else ({
                onUserInteraction()
                if (!leaving && !bookWorking && !snapshotWorking && failure == null) {
                    // Never hand a new account a jar preseeded with another account's auxiliary origins.
                    webView = null
                    cleanSignIn = true
                }
            }),
            onComplete = run {
                val currentPageUrl = session.currentAllowedUrl() ?: webView?.url
                val previewBlocked = credentialPreview != null && previewUrlAtSave != null &&
                    previewGenerationAtSave == session.documentGeneration() &&
                    (currentPageUrl == null || previewUrlAtSave == currentPageUrl)
                if (readPreview || previewBlocked) null else ({
                    onUserInteraction()
                    if (!leaving && !bookWorking && !snapshotWorking && failure == null) {
                        leaving = true
                        scope.launch(Dispatchers.Main.immediate) {
                            verificationWork = currentCoroutineContext()[Job]
                            try {
                                if (!onCompleted(false) {
                                        saveBrowserCredentials(renewal = sessionSeeded && !cleanSignIn, requireBoundDocument = false)
                                    }) {
                                    failure = VerificationRouteFailure.NOT_AUTHORIZED
                                }
                            } catch (_: CredentialPreviewOnly) {
                                // Unpersistable credentials do not close the live browser.
                            } catch (_: CredentialUidPending) {
                                // Keep the pending UID retry available in the foreground.
                            } catch (cancelled: CancellationException) {
                                currentCoroutineContext().ensureActive()
                            } catch (_: Exception) {
                                failure = VerificationRouteFailure.START_FAILED
                            } finally { leaving = false }
                        }
                    }
                })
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
    verifiedPageOpenLabel: String,
    verifiedPageUnboundMessage: String,
    useCurrentPageLabel: String,
    onOpenRequestedPage: (() -> Unit)?,
    onUseCurrentPage: (() -> Unit)?,
    onCancel: () -> Unit,
    onUserInteraction: () -> Unit,
    credentialPreviewMessage: String?,
    pendingUid: Boolean,
    completing: Boolean,
    onRetryUid: (() -> Unit)?,
    completionLabel: String,
    onStartNewSignIn: (() -> Unit)?,
    onComplete: (() -> Unit)?,
    modifier: Modifier,
) {
    BackHandler {
        onUserInteraction()
        onCurrentUrlChanged(null)
        if (!completing && webView.canGoBack()) webView.goBack() else onCancel()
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
                        text = useCurrentPageLabel,
                        onClick = onUseCurrentPage,
                        enabled = !bookWorking,
                        working = snapshotWorking,
                        workingText = stringResource(R.string.verification_snapshot_working),
                        modifier = Modifier.testTag("verification-use-current-page"),
                    )
                }
                if (onRetryUid != null) {
                    TsuyomiTonalIconButton(
                        imageVector = TsuyomiIcons.Refresh,
                        contentDescription = stringResource(R.string.verification_retry_account),
                        onClick = onRetryUid,
                        enabled = !snapshotWorking && !bookWorking && !completing,
                    )
                }
                if (onStartNewSignIn != null) {
                    TsuyomiVerificationAction(
                        text = stringResource(R.string.verification_start_new_sign_in),
                        onClick = onStartNewSignIn,
                        enabled = !snapshotWorking && !bookWorking && !completing,
                        tonal = true,
                    )
                }
                if (onComplete != null) {
                    TsuyomiVerificationAction(
                        text = completionLabel,
                        onClick = onComplete,
                        enabled = !snapshotWorking && !bookWorking && !completing,
                        tonal = snapshotActionAvailable,
                    )
                }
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

            if (blockedNavigation || snapshotFailure != VerifiedPageFailure.NONE || bookFailure || bookWorking ||
                credentialPreviewMessage != null || pendingUid) {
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
                        if (pendingUid) Text(stringResource(R.string.verification_account_pending), style = MaterialTheme.typography.bodyMedium)
                        if (credentialPreviewMessage != null) Text(credentialPreviewMessage, style = MaterialTheme.typography.bodyMedium)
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
                                    VerifiedPageFailure.NOT_READY -> stringResource(R.string.verification_snapshot_loading)
                                    VerifiedPageFailure.UNBOUND -> verifiedPageUnboundMessage
                                    VerifiedPageFailure.WRONG_TARGET -> stringResource(R.string.verification_snapshot_wrong_target)
                                    VerifiedPageFailure.SIGN_IN_REQUIRED -> stringResource(R.string.source_book_session_required)
                                    VerifiedPageFailure.VERIFICATION_REQUIRED -> stringResource(R.string.source_book_verification_required)
                                    VerifiedPageFailure.RESPONSE_LIMIT -> stringResource(R.string.verification_snapshot_response_limit)
                                    VerifiedPageFailure.REJECTED -> stringResource(R.string.verification_snapshot_rejected)
                                    VerifiedPageFailure.NONE -> error("Snapshot failure is absent")
                                },
                                modifier = Modifier.padding(top = if (blockedNavigation) TsuyomiSpacing.Sm else 0.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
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
