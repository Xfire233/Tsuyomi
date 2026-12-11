/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.tsuyomi.core.security.CredentialStorageException
import org.tsuyomi.core.security.SourceCredentialHandoverKind
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.core.webview.BrowserCredentialCapture
import org.tsuyomi.core.webview.CookieMetadataCompletionFailure
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** A controlled stop: the old session is not available, but the visible browser can continue. */
internal class CredentialPreviewOnly(val metadataFailure: CookieMetadataCompletionFailure? = null) :
    IllegalStateException("Only visible browser preview is available")

internal class CredentialUidPending : IllegalStateException("Foreground account verification is pending")

/** The app, not the WebView or the login page, resolves the installed publisher and UID policy. */
internal class InteractiveCredentialCompletion(
    private val context: Context,
    private val packageInfo: VerifiedHxpPackage,
    private val credentials: SourceCredentialStore,
) {
    private val sourceId = packageInfo.manifest.sourceId.value
    val binding = SourceGatewayFactory.handoverBinding(packageInfo)
    private val sessions = VerifiedBrowserSessionStore(credentials)
    @Volatile private var ownGeneration: String? = null

    fun pendingGeneration(openedGeneration: String?): String? = credentials.handoverState(sourceId).let { state ->
        state.generation.takeIf { state.kind == SourceCredentialHandoverKind.AWAITING_UID && state.binding == binding &&
            it == (ownGeneration ?: openedGeneration) }
    }

    suspend fun save(
        capture: BrowserCredentialCapture,
        openedGeneration: String,
        openedRevisions: Map<String, String?>,
        renewal: Boolean,
        current: () -> Boolean,
    ) {
        val uidRequired = !renewal && SourceGatewayFactory.requiresStableHandoverUid(packageInfo)
        val operation = currentCoroutineContext()
        fun admitted() = current() && capture.current()
        val generation = SourceGatewayFactory.withSourcePublication(context) {
            operation.ensureActive()
            if (!withContext(Dispatchers.Main.immediate) { admitted() }) throw CancellationException("Verification retired")
            credentials.withMutation {
                val expected = ownGeneration ?: openedGeneration
                val state = credentials.handoverState(sourceId)
                if (state.generation != expected || ownGeneration == null && state.kind == SourceCredentialHandoverKind.READY &&
                    openedRevisions.any { (origin, revision) ->
                        credentials.recordRevision(SourceCredentialPartition(sourceId, HttpsOrigin(origin))) != revision
                    }) throw CancellationException("Saved credentials changed during verification")

                val previous = packageInfo.manifest.capabilities.cookies.origins.associate { origin ->
                    origin.canonical to try {
                        sessions.getSnapshot(SourceCredentialPartition(sourceId, origin))?.session
                    } catch (failure: CredentialStorageException) {
                        if (renewal) throw failure else null
                    }
                }
                val metadataFailure = capture.metadataFailure ?: if (previous.any { (origin, saved) ->
                        saved?.cookieInfo != null && capture.sessions[origin]?.let { it.cookieInfo == null } == true
                    }) CookieMetadataCompletionFailure.INCOMPLETE_CAPTURE else null
                val insufficient = metadataFailure != null || capture.sessions.values.all { it == null } ||
                    renewal && previous.any { (origin, saved) -> saved != null && capture.sessions[origin] == null }
                if (insufficient) {
                    if (state.kind != SourceCredentialHandoverKind.AWAITING_UID &&
                        state.kind != SourceCredentialHandoverKind.REVERIFICATION_REQUIRED) {
                        check(credentials.requireReverification(binding, expected))
                        ownGeneration = credentials.handoverState(sourceId).generation
                    }
                    throw CredentialPreviewOnly(metadataFailure)
                }
                if (renewal) {
                    check(sessions.refreshReady(binding, expected, capture.sessions))
                    return@withMutation null
                }
                // These are two separate durable transitions. Cancellation or crash after the first
                // can leave the source pending, never authorise an old or partial origin set.
                SourceGatewayFactory.revokeExplicitForegroundVerification(sourceId)
                org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(sourceId)
                val pending = credentials.beginHandover(binding, expected)
                    ?: throw CancellationException("Credential generation retired")
                ownGeneration = pending
                operation.ensureActive()
                if (!withContext(Dispatchers.Main.immediate) { admitted() }) throw CancellationException("Verification retired")
                check(sessions.completeHandover(binding, pending, capture.sessions, uidRequired))
                val committed = credentials.handoverState(sourceId).generation
                ownGeneration = committed
                committed.takeIf { uidRequired }
            }
        }
        if (generation != null) retry(generation, ::admitted)
    }

    /**
     * Best-effort cookie save for an explicit user-confirmed verified-page return (`使用当前页面`)
     * that never left its opening lineage. Never revokes a healthy session into re-verification.
     */
    suspend fun persistSameSessionCookiesIfEligible(
        capture: BrowserCredentialCapture,
        openedGeneration: String,
        openedRevisions: Map<String, String?>,
        renewal: Boolean,
        current: () -> Boolean,
    ): Boolean {
        if (capture.metadataFailure != null || capture.sessions.values.all { it == null }) return false
        if (!renewal && SourceGatewayFactory.requiresStableHandoverUid(packageInfo)) return false
        val operation = currentCoroutineContext()
        fun admitted() = current() && capture.current()
        return SourceGatewayFactory.withSourcePublication(context) {
            operation.ensureActive()
            if (!withContext(Dispatchers.Main.immediate) { admitted() }) return@withSourcePublication false
            credentials.withMutation {
                val expected = ownGeneration ?: openedGeneration
                val state = credentials.handoverState(sourceId)
                if (state.kind != SourceCredentialHandoverKind.READY || state.generation != expected ||
                    (ownGeneration == null && openedRevisions.any { (origin, revision) ->
                        credentials.recordRevision(SourceCredentialPartition(sourceId, HttpsOrigin(origin))) != revision
                    })) return@withMutation false
                val previous = packageInfo.manifest.capabilities.cookies.origins.associate { origin ->
                    origin.canonical to try {
                        sessions.getSnapshot(SourceCredentialPartition(sourceId, origin))?.session
                    } catch (_: CredentialStorageException) {
                        return@withMutation false
                    }
                }
                if (renewal) {
                    if (previous.any { (origin, saved) -> saved != null && capture.sessions[origin] == null }) {
                        return@withMutation false
                    }
                    if (previous.any { (origin, saved) ->
                            saved?.cookieInfo != null && capture.sessions[origin]?.let { it.cookieInfo == null } == true
                        }) return@withMutation false
                } else if (previous.values.any { it != null }) {
                    return@withMutation false
                }
                sessions.refreshReady(binding, expected, capture.sessions)
            }
        }
    }

    suspend fun retry(generation: String, current: () -> Boolean) {
        val pending = withContext(Dispatchers.IO) { pendingGeneration(generation) }
        if (!current() || pending != generation ||
            !SourceGatewayFactory.verifyHandoverUid(context, packageInfo, generation, current)) throw CredentialUidPending()
    }
}
