/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryRemoveResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryTargetsResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceHomePage
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.SourceExtensionClient
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

internal interface SourceFlowSession : Closeable {
    /** Optional only for legacy test sessions; installed companions always expose the real SDK. */
    val projections: SourceExtensionClient? get() = null
    val credentialAuthority: String? get() = null
    val credentialStorageRevision: String? get() = null
    val hasCurrentHandover: Boolean get() = true
    val handoverGeneration: String? get() = null
    fun rebindPromotedRevision(previousRevision: String, promotedRevision: String) {}
    /** Saved-content ownership only; never interchangeable with ownerGeneration or request admission. */
    val durableOwner: String? get() = null
    suspend fun closeAndAwait() = close()
    suspend fun searchDescriptor(): org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor? = null
    suspend fun home(
        selectedFilters: Map<String, String>,
        cursor: String?,
        offlineOnly: Boolean = false,
        admission: (suspend () -> Unit)? = null,
    ): SourceHomePage = error("Source Home is unavailable")
    suspend fun homeRequestUrl(
        selectedFilters: Map<String, String>,
        cursor: String?,
    ): String = error("Source Home request inspection is unavailable")
    suspend fun homeVerifiedPage(
        selectedFilters: Map<String, String>,
        cursor: String?,
        snapshot: CapturedVerifiedPage,
        admission: (suspend () -> Unit)? = null,
    ): SourceHomePage = error("Verified-page Source Home is unavailable")
    suspend fun detail(remoteBookId: String, offlineOnly: Boolean = false, admission: (suspend () -> Unit)? = null): SourceBookDetail
    suspend fun detailRequestUrl(remoteBookId: String): String = error("Detail request inspection is unavailable")
    suspend fun detailVerifiedPage(
        remoteBookId: String,
        snapshot: CapturedVerifiedPage,
        admission: (suspend () -> Unit)? = null,
    ): SourceBookDetail = error("Verified-page detail is unavailable")
    suspend fun directory(remoteBookId: String, offlineOnly: Boolean = false, admission: (suspend () -> Unit)? = null): SourceDirectory
    suspend fun directoryRequestUrl(remoteBookId: String): String = error("Directory request inspection is unavailable")
    suspend fun directoryVerifiedPage(
        remoteBookId: String,
        snapshot: CapturedVerifiedPage,
        admission: (suspend () -> Unit)? = null,
    ): SourceDirectory = error("Verified-page directory is unavailable")
    suspend fun chapterRequestUrl(chapter: SourceChapter, remoteBookId: String): String =
        error("Chapter request inspection is unavailable")
    suspend fun chapterVerifiedPage(
        chapter: SourceChapter,
        remoteBookId: String,
        snapshot: CapturedVerifiedPage,
        admission: (suspend () -> Unit)? = null,
    ): ReaderDocument = error("Verified-page chapter is unavailable")
    suspend fun chapter(chapter: SourceChapter, remoteBookId: String, offlineOnly: Boolean = false, admission: (suspend () -> Unit)? = null): ReaderDocument
    suspend fun listRemoteLibrary(cursor: String?, admission: (suspend () -> Unit)? = null): RemoteLibraryPage
    suspend fun addRemoteLibrary(remoteBookId: String, directActionToken: String): RemoteLibraryAddResult
    suspend fun removeRemoteLibrary(remoteBookId: String, directActionToken: String): RemoteLibraryRemoveResult
    suspend fun moveRemoteLibrary(remoteBookId: String, targetId: String, directActionToken: String): RemoteLibraryMoveResult
    suspend fun listRemoteTargets(admission: (suspend () -> Unit)? = null): RemoteLibraryTargetsResult
}

internal class ExtensionSourceFlowSession(
    private val delegate: SourceExtensionClient,
    private val verifiedPageClient: suspend (CapturedVerifiedPage) -> SourceExtensionClient,
    override val credentialAuthority: String,
    credentialStorageRevision: String,
    private val durableIdentity: () -> String = { "unknown" },
    private val handoverCurrent: () -> Boolean = { true },
    override val handoverGeneration: String? = null,
) : SourceFlowSession {
    private val storageRevision = java.util.concurrent.atomic.AtomicReference(credentialStorageRevision)
    override val credentialStorageRevision: String get() = storageRevision.get()
    override val projections: SourceExtensionClient get() = delegate
    override val durableOwner: String? get() = try { durableIdentity() } catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
    override val hasCurrentHandover: Boolean get() = handoverCurrent()
    override fun rebindPromotedRevision(previousRevision: String, promotedRevision: String) {
        storageRevision.compareAndSet(previousRevision, promotedRevision)
    }
    override suspend fun searchDescriptor() = delegate.searchDescriptor()
    override suspend fun home(selectedFilters: Map<String, String>, cursor: String?, offlineOnly: Boolean, admission: (suspend () -> Unit)?) =
        delegate.home(selectedFilters, cursor, offlineOnly, admission)
    override suspend fun homeRequestUrl(selectedFilters: Map<String, String>, cursor: String?) =
        delegate.homeRequestUrl(selectedFilters, cursor)
    override suspend fun homeVerifiedPage(
        selectedFilters: Map<String, String>,
        cursor: String?,
        snapshot: CapturedVerifiedPage,
        admission: (suspend () -> Unit)?,
    ): SourceHomePage = verifiedPageClient(snapshot).useAndAwait { client ->
        client.home(selectedFilters, cursor, offlineOnly = false, admission = admission)
    }
    override suspend fun detail(remoteBookId: String, offlineOnly: Boolean, admission: (suspend () -> Unit)?) = nativeProjection { delegate.detail(remoteBookId, offlineOnly, admission) }
    override suspend fun detailRequestUrl(remoteBookId: String) = delegate.detailRequestUrl(remoteBookId)
    override suspend fun detailVerifiedPage(remoteBookId: String, snapshot: CapturedVerifiedPage, admission: (suspend () -> Unit)?) =
        verifiedPageClient(snapshot).useAndAwait { client -> client.detail(remoteBookId, offlineOnly = false, admission = admission) }
    override suspend fun directory(remoteBookId: String, offlineOnly: Boolean, admission: (suspend () -> Unit)?) = nativeProjection { delegate.directory(remoteBookId, offlineOnly, admission) }
    override suspend fun directoryRequestUrl(remoteBookId: String) = delegate.directoryRequestUrl(remoteBookId)
    override suspend fun directoryVerifiedPage(remoteBookId: String, snapshot: CapturedVerifiedPage, admission: (suspend () -> Unit)?) =
        verifiedPageClient(snapshot).useAndAwait { client -> client.directory(remoteBookId, offlineOnly = false, admission = admission) }
    override suspend fun chapterRequestUrl(chapter: SourceChapter, remoteBookId: String) =
        delegate.chapterRequestUrl(chapter, remoteBookId)
    override suspend fun chapterVerifiedPage(
        chapter: SourceChapter,
        remoteBookId: String,
        snapshot: CapturedVerifiedPage,
        admission: (suspend () -> Unit)?,
    ) = verifiedPageClient(snapshot).useAndAwait { client ->
        client.chapter(chapter, remoteBookId, offlineOnly = false, admission = admission)
    }
    override suspend fun chapter(chapter: SourceChapter, remoteBookId: String, offlineOnly: Boolean, admission: (suspend () -> Unit)?) =
        nativeProjection { delegate.chapter(chapter, remoteBookId, offlineOnly, admission) }
    override suspend fun listRemoteLibrary(cursor: String?, admission: (suspend () -> Unit)?) = delegate.listRemoteLibrary(cursor, admission)
    override suspend fun addRemoteLibrary(remoteBookId: String, directActionToken: String) =
        delegate.addRemoteLibrary(remoteBookId, directActionToken)
    override suspend fun removeRemoteLibrary(remoteBookId: String, directActionToken: String) =
        delegate.removeRemoteLibrary(remoteBookId, directActionToken)
    override suspend fun moveRemoteLibrary(remoteBookId: String, targetId: String, directActionToken: String) =
        delegate.moveRemoteLibrary(remoteBookId, targetId, directActionToken)
    override suspend fun listRemoteTargets(admission: (suspend () -> Unit)?) = delegate.listRemoteTargets(admission)
    override fun close() {
        delegate.close()
    }

    override suspend fun closeAndAwait() = delegate.closeAndAwait()

}

internal suspend fun <T> nativeProjection(block: suspend () -> T): T = try {
    block()
} catch (error: org.tsuyomi.source.extensionmanager.SourceProjectionException) {
    val code = when (error.code) {
        org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.LOGIN_REQUIRED,
        org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.SESSION_EXPIRED -> SourceErrorCode.SESSION_REQUIRED
        org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.VERIFICATION_REQUIRED -> SourceErrorCode.VERIFICATION_REQUIRED
        org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.ACCESS_DENIED -> SourceErrorCode.ACCESS_DENIED
        org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.CANCELLED -> SourceErrorCode.EXTENSION_CANCELLED
        org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.RATE_LIMITED -> SourceErrorCode.RATE_LIMITED
        org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.EMPTY_CONTENT -> SourceErrorCode.EMPTY_SOURCE_RESPONSE
        org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.MALFORMED -> SourceErrorCode.MALFORMED_SOURCE_RESPONSE
        else -> SourceErrorCode.EXTENSION_RUNTIME_FAILURE
    }
    throw SourceException(code, SourceDiagnostic("source-projection", "source-native-read", error.code.wireValue)).apply { initCause(error) }
}

/** Host-only cause traversal; no source contract or JS field carries recovery authority. */
internal fun SourceException.nativeReadVerification(): org.tsuyomi.source.extensionmanager.SourceReadVerification? =
    (cause as? org.tsuyomi.source.extensionmanager.SourceProjectionException)?.readVerification

internal data class ActiveSourceSession(
    val packageInfo: VerifiedHxpPackage,
    val ownerGeneration: Long,
)
internal enum class SourceSessionOpenResult {
    ALREADY_OPEN,
    OPENED,
    PACKAGE_CHANGED,
    SUPERSEDED,
    UNAVAILABLE,
}

private enum class PendingOpenOutcome { READY, CANCELLED, SUPERSEDED, UNAVAILABLE }

private data class PendingSourceOpen(
    val packageInfo: VerifiedHxpPackage,
    val generation: Long,
    val completion: CompletableDeferred<PendingOpenOutcome> = CompletableDeferred(),
)

private sealed interface SourceOpenRequest {
    data class Start(
        val pending: PendingSourceOpen,
        val previousClient: SourceFlowSession?,
        val superseded: PendingSourceOpen?,
        val packageChanged: Boolean,
    ) : SourceOpenRequest

    data class Wait(val pending: PendingSourceOpen) : SourceOpenRequest
    data class Unavailable(
        val previousClient: SourceFlowSession?,
        val invalidated: PendingSourceOpen?,
    ) : SourceOpenRequest
}

internal class PreparedSourceSession internal constructor(
    internal val owner: SourceSessionOwner,
    internal val packageInfo: VerifiedHxpPackage,
    internal val expectedPackageSha256: String?,
    internal val expectedGeneration: Long,
    internal val client: SourceFlowSession,
) {
    internal var consumed = false
}


internal class SourceSessionOwner(
    val directActionTokens: DirectActionTokenRegistry,
    private val openSession: suspend (VerifiedHxpPackage) -> SourceFlowSession,
    private val isPackageTrusted: (VerifiedHxpPackage) -> Boolean,
) : Closeable {
    private val lock = Any()
    private var client by mutableStateOf<SourceFlowSession?>(null, referentialEqualityPolicy())
    private var activePackage: VerifiedHxpPackage? = null
    private var openGeneration by mutableLongStateOf(0L)
    private var statePackageSha256: String? = null
    private var closed = false
    private var opening: PendingSourceOpen? = null
    private var requestedPackageSha256: String? = null
    private val preparedSessions = mutableSetOf<PreparedSourceSession>()
    private val preparingSources = mutableMapOf<Any, String>()

    suspend fun open(
        packageInfo: VerifiedHxpPackage,
        onPackageChanged: () -> Unit = {},
        forceReopen: Boolean = false,
        expectedGeneration: Long? = null,
    ): SourceSessionOpenResult {
        // This check takes credential custody; do not hold the session monitor while it runs.
        if (!forceReopen && !currentHandoverFor(packageInfo)) removeSource(packageInfo.manifest.sourceId.value)
        while (true) {
            val request = synchronized(lock) {
                checkOpen()
                if (expectedGeneration != null && openGeneration != expectedGeneration) {
                    return SourceSessionOpenResult.SUPERSEDED
                }
                if (forceReopen && activePackage?.packageSha256 != packageInfo.packageSha256) {
                    return SourceSessionOpenResult.SUPERSEDED
                }
                requestedPackageSha256 = packageInfo.packageSha256
                if (!isPackageTrusted(packageInfo)) {
                    openGeneration += 1
                    val invalidated = opening
                    opening = null
                    val previous = client
                    client = null
                    activePackage = null
                    SourceOpenRequest.Unavailable(previous, invalidated)
                } else if (!forceReopen && readyClientLocked(packageInfo) != null) {
                    return SourceSessionOpenResult.ALREADY_OPEN
                } else {
                    val currentOpening = opening
                    if (currentOpening?.packageInfo?.packageSha256 == packageInfo.packageSha256) {
                        SourceOpenRequest.Wait(currentOpening)
                    } else {
                        openGeneration += 1
                        val pending = PendingSourceOpen(packageInfo, openGeneration)
                        val previous = client
                        val superseded = opening
                        client = null
                        activePackage = null
                        opening = pending
                        SourceOpenRequest.Start(
                            pending = pending,
                            previousClient = previous,
                            superseded = superseded,
                            packageChanged = statePackageSha256 != packageInfo.packageSha256,
                        )
                    }
                }
            }

            when (request) {
                is SourceOpenRequest.Unavailable -> {
                    request.invalidated?.completion?.complete(PendingOpenOutcome.UNAVAILABLE)
                    request.previousClient?.close()
                    discardStalePreparations()
                    return SourceSessionOpenResult.UNAVAILABLE
                }
                is SourceOpenRequest.Wait -> {
                    val result = awaitOpen(packageInfo, request.pending)
                    if (result != null) return result
                }
                is SourceOpenRequest.Start -> {
                    request.superseded?.completion?.complete(PendingOpenOutcome.SUPERSEDED)
                    request.previousClient?.close()
                    discardStalePreparations()
                    if (request.packageChanged) {
                        try {
                            if (!performWhenOpening(request.pending) { onPackageChanged() }) {
                                request.pending.completion.complete(PendingOpenOutcome.SUPERSEDED)
                                return SourceSessionOpenResult.SUPERSEDED
                            }
                        } catch (error: Throwable) {
                            if (failPendingOpen(request.pending, error, cancelled = false)) throw error
                            return SourceSessionOpenResult.SUPERSEDED
                        }
                    }
                    val openedClient = try {
                        openSession(packageInfo)
                    } catch (cancelled: CancellationException) {
                        failPendingOpen(request.pending, cancelled, cancelled = true)
                        throw cancelled
                    } catch (error: Throwable) {
                        if (failPendingOpen(request.pending, error, cancelled = false)) throw error
                        return SourceSessionOpenResult.SUPERSEDED
                    }

                    val outcome = try {
                        currentCoroutineContext().ensureActive()
                        if (!openedClient.hasCurrentHandover) throw CancellationException("Source handover retired while opening")
                        synchronized(lock) {
                            when {
                                closed -> PendingOpenOutcome.UNAVAILABLE
                                openGeneration != request.pending.generation || opening !== request.pending ->
                                    PendingOpenOutcome.SUPERSEDED
                                !isPackageTrusted(packageInfo) -> {
                                    opening = null
                                    PendingOpenOutcome.UNAVAILABLE
                                }
                                else -> {
                                    client = openedClient
                                    activePackage = packageInfo
                                    statePackageSha256 = packageInfo.packageSha256
                                    opening = null
                                    request.pending.completion.complete(PendingOpenOutcome.READY)
                                    PendingOpenOutcome.READY
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        openedClient.closeAndAwait()
                        failPendingOpen(request.pending, cancelled, cancelled = true)
                        throw cancelled
                    } catch (error: Throwable) {
                        openedClient.closeAndAwait()
                        if (failPendingOpen(request.pending, error, cancelled = false)) throw error
                        return SourceSessionOpenResult.SUPERSEDED
                    }

                    if (outcome != PendingOpenOutcome.READY) {
                        openedClient.closeAndAwait()
                        request.pending.completion.complete(outcome)
                        val result = awaitOpen(packageInfo, request.pending)
                        if (result != null) return result
                    }

                    return synchronized(lock) {
                        when {
                            readyClientLocked(packageInfo) == null && closed -> SourceSessionOpenResult.UNAVAILABLE
                            readyClientLocked(packageInfo) == null -> SourceSessionOpenResult.SUPERSEDED
                            request.packageChanged -> SourceSessionOpenResult.PACKAGE_CHANGED
                            else -> SourceSessionOpenResult.OPENED
                        }
                    }
                }
            }
        }
    }

    private suspend fun awaitOpen(
        packageInfo: VerifiedHxpPackage,
        pending: PendingSourceOpen,
    ): SourceSessionOpenResult? {
        val outcome = pending.completion.await()
        return synchronized(lock) {
            if (readyClientLocked(packageInfo) != null) {
                SourceSessionOpenResult.ALREADY_OPEN
            } else when {
                closed || outcome == PendingOpenOutcome.UNAVAILABLE || !isPackageTrusted(packageInfo) ->
                    SourceSessionOpenResult.UNAVAILABLE
                outcome == PendingOpenOutcome.CANCELLED &&
                    (openGeneration == pending.generation || opening?.packageInfo?.packageSha256 == packageInfo.packageSha256) -> null
                outcome == PendingOpenOutcome.SUPERSEDED || openGeneration != pending.generation ->
                    SourceSessionOpenResult.SUPERSEDED
                else -> SourceSessionOpenResult.UNAVAILABLE
            }
        }
    }

    private fun failPendingOpen(
        pending: PendingSourceOpen,
        failure: Throwable,
        cancelled: Boolean,
    ): Boolean {
        val current = synchronized(lock) {
            if (opening === pending) {
                opening = null
                true
            } else false
        }
        if (current) {
            if (cancelled) pending.completion.complete(PendingOpenOutcome.CANCELLED)
            else pending.completion.completeExceptionally(failure)
        } else {
            pending.completion.complete(PendingOpenOutcome.SUPERSEDED)
        }
        return current
    }

    private fun performWhenOpening(pending: PendingSourceOpen, action: () -> Unit): Boolean =
        synchronized(lock) {
            if (closed || openGeneration != pending.generation || opening !== pending) return@synchronized false
            action()
            true
        }

    suspend fun prepare(packageInfo: VerifiedHxpPackage): PreparedSourceSession? {
        if (!isPackageTrusted(packageInfo)) return null
        val preparation = Any()
        val (expectedPackageSha256, expectedGeneration) = synchronized(lock) {
            checkOpen()
            preparingSources[preparation] = packageInfo.manifest.sourceId.value
            activePackage?.packageSha256 to openGeneration
        }
        try {
            val preparedClient = openSession(packageInfo)
            if (!preparedClient.hasCurrentHandover) { preparedClient.closeAndAwait(); return null }
            try {
                currentCoroutineContext().ensureActive()
            } catch (cancelled: CancellationException) {
                preparedClient.closeAndAwait()
                throw cancelled
            }
            val prepared = PreparedSourceSession(
                owner = this,
                packageInfo = packageInfo,
                expectedPackageSha256 = expectedPackageSha256,
                expectedGeneration = expectedGeneration,
                client = preparedClient,
            )
            val registered = synchronized(lock) {
                if (closed || preparation !in preparingSources || openGeneration != expectedGeneration ||
                    activePackage?.packageSha256 != expectedPackageSha256 || !isPackageTrusted(packageInfo)) false
                else { preparedSessions.add(prepared); true }
            }
            if (!registered) { preparedClient.closeAndAwait(); return null }
            return prepared
        } finally {
            synchronized(lock) { preparingSources.remove(preparation) }
        }
    }

    fun commitPrepared(prepared: PreparedSourceSession): Boolean {
        if (!prepared.client.hasCurrentHandover) { discardPrepared(prepared); return false }
        val committed: Pair<SourceFlowSession?, PendingSourceOpen?>? = synchronized(lock) {
            check(prepared.owner === this) { "Prepared session belongs to another owner" }
            checkOpen()
            if (
                prepared.consumed ||
                !isPackageTrusted(prepared.packageInfo) ||
                activePackage?.packageSha256 != prepared.expectedPackageSha256 ||
                openGeneration != prepared.expectedGeneration
            ) {
                null
            } else {
                prepared.consumed = true
                preparedSessions.remove(prepared)
                openGeneration += 1
                val previous = client
                val invalidated = opening
                opening = null
                requestedPackageSha256 = prepared.packageInfo.packageSha256
                client = prepared.client
                activePackage = prepared.packageInfo
                statePackageSha256 = prepared.packageInfo.packageSha256
                previous to invalidated
            }
        }
        val (previousClient, invalidated) = committed ?: run { discardPrepared(prepared); return false }
        invalidated?.completion?.complete(PendingOpenOutcome.SUPERSEDED)
        previousClient?.close()
        discardStalePreparations()
        return true
    }

    fun discardPrepared(prepared: PreparedSourceSession) {
        val client = synchronized(lock) {
            check(prepared.owner === this) { "Prepared session belongs to another owner" }
            if (prepared.consumed) null else {
                prepared.consumed = true
                preparedSessions.remove(prepared)
                prepared.client
            }
        }
        client?.close()
    }

    private fun discardStalePreparations() {
        val stale = synchronized(lock) {
            preparedSessions.filter { closed || it.expectedGeneration != openGeneration || !isPackageTrusted(it.packageInfo) }
                .onEach { it.consumed = true; preparedSessions.remove(it) }
                .map { it.client }
        }
        stale.forEach { it.close() }
    }

    val generation: Long get() = synchronized(lock) { openGeneration }

    private fun handoverClient(sourceId: String): SourceFlowSession? = synchronized(lock) {
        client.takeIf { activePackage?.manifest?.sourceId?.value == sourceId }
    }

    fun currentHandoverFor(packageInfo: VerifiedHxpPackage): Boolean =
        handoverClient(packageInfo.manifest.sourceId.value)?.hasCurrentHandover != false

    fun hasRetiredHandover(sourceId: String): Boolean = handoverClient(sourceId)?.hasCurrentHandover == false

    fun active(): ActiveSourceSession? {
        val (active, currentClient) = synchronized(lock) {
            checkOpen()
            val installed = activePackage ?: return null
            val currentClient = client?.takeIf { isPackageTrusted(installed) } ?: return null
            ActiveSourceSession(installed, openGeneration) to currentClient
        }
        return active.takeIf { currentClient.hasCurrentHandover }
    }

    fun clientFor(active: ActiveSourceSession): SourceFlowSession? =
        synchronized(lock) { clientForLocked(active) }?.takeIf { it.hasCurrentHandover }

    /** Display-only projection; still excludes credentials retired by handover. */
    fun clientForDisplayOnly(packageInfo: VerifiedHxpPackage, expectedOwnerGeneration: Long?): SourceFlowSession? = synchronized(lock) {
        // Observe completion even while the opening package is not yet published.
        val capturedClient = client
        val generation = openGeneration
        if (closed) return@synchronized null
        val installed = activePackage ?: return@synchronized null
        if (installed.packageSha256 != packageInfo.packageSha256 ||
            installed.manifest.sourceId.value != packageInfo.manifest.sourceId.value ||
            installed.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
            expectedOwnerGeneration != null && expectedOwnerGeneration != generation) return@synchronized null
        capturedClient
    }?.takeIf { it.hasCurrentHandover }

    fun performWithCurrentClient(
        active: ActiveSourceSession,
        expectedClient: SourceFlowSession,
        action: () -> Unit,
    ): Boolean {
        if (!expectedClient.hasCurrentHandover) return false
        return synchronized(lock) {
            if (clientForLocked(active) !== expectedClient) return@synchronized false
            action()
            true
        }
    }

    private fun clientForLocked(active: ActiveSourceSession): SourceFlowSession? {
        if (closed || active.ownerGeneration != openGeneration) return null
        val installed = activePackage ?: return null
        if (
            installed.packageSha256 != active.packageInfo.packageSha256 ||
            installed.manifest.sourceId.value != active.packageInfo.manifest.sourceId.value ||
            installed.effectiveGrantFingerprint != active.packageInfo.effectiveGrantFingerprint ||
            !isPackageTrusted(installed)
        ) return null
        return client
    }

    fun performWhenReady(packageInfo: VerifiedHxpPackage, action: () -> Unit): Boolean {
        val ready = synchronized(lock) { readyClientLocked(packageInfo) } ?: return false
        if (!ready.hasCurrentHandover) return false
        return synchronized(lock) {
            if (readyClientLocked(packageInfo) !== ready) return@synchronized false
            action()
            true
        }
    }

    fun performForLatestRequest(packageInfo: VerifiedHxpPackage, action: () -> Unit): Boolean =
        synchronized(lock) {
            if (closed || requestedPackageSha256 != packageInfo.packageSha256) return@synchronized false
            action()
            true
        }

    private fun readyClientLocked(packageInfo: VerifiedHxpPackage): SourceFlowSession? {
        if (closed) return null
        val installed = activePackage ?: return null
        if (
            installed.packageSha256 != packageInfo.packageSha256 ||
            installed.manifest.sourceId.value != packageInfo.manifest.sourceId.value ||
            installed.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
            !isPackageTrusted(installed)
        ) return null
        return client
    }

    fun requireClient(): SourceFlowSession = requireClientOrNull() ?: throw SourceException(
        code = SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
        diagnostic = SourceDiagnostic("source-unavailable", "source-session", "source-untrusted-or-closed"),
    )

    fun requireClientOrNull(): SourceFlowSession? = synchronized(lock) {
        checkOpen()
        val installed = activePackage ?: return@synchronized null
        client?.takeIf { isPackageTrusted(installed) }
    }?.takeIf { it.hasCurrentHandover }

    fun hasUntrustedActivePackage(): Boolean = synchronized(lock) {
        checkOpen()
        activePackage?.let { !isPackageTrusted(it) } == true
    }

    suspend fun reopen(): SourceSessionOpenResult? {
        val (packageInfo, generation) = synchronized(lock) {
            checkOpen()
            val installed = activePackage?.takeIf { client != null } ?: return null
            installed to openGeneration
        }
        return open(packageInfo, forceReopen = true, expectedGeneration = generation)
    }

    /** Retires only this source's foreground/pending session and prepared opens. */
    fun removeSource(sourceId: String, onForegroundRemoved: () -> Unit = {}): Boolean {
        var foregroundRemoved = false
        val (previousClient, invalidated, discarded) = synchronized(lock) {
            checkOpen()
            preparingSources.entries.removeAll { it.value == sourceId }
            val active = activePackage
            val activeMatches = active?.manifest?.sourceId?.value == sourceId
            val pending = opening?.takeIf { it.packageInfo.manifest.sourceId.value == sourceId }
            foregroundRemoved = activeMatches || pending != null
            val preparations = preparedSessions.filter { foregroundRemoved || it.packageInfo.manifest.sourceId.value == sourceId }
                .onEach { it.consumed = true; preparedSessions.remove(it) }
            val previous = if (activeMatches) client else null
            if (foregroundRemoved) {
                openGeneration += 1
                if (activeMatches) {
                    client = null
                    activePackage = null
                }
                if (pending != null) opening = null
                statePackageSha256 = null
                requestedPackageSha256 = null
            }
            Triple(previous, pending, preparations)
        }
        invalidated?.completion?.complete(PendingOpenOutcome.UNAVAILABLE)
        var failure: Exception? = null
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (error: Exception) {
                val previous = failure
                if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
            }
        }
        if (foregroundRemoved) attempt(onForegroundRemoved)
        attempt { previousClient?.close() }
        discarded.forEach { prepared -> attempt { prepared.client.close() } }
        failure?.let { throw it }
        return foregroundRemoved
    }
    fun updateSessionCredentialStorageRevision(
        sourceId: String,
        packageSha256: String,
        expectedEffectiveGrantFingerprint: String?,
        expectedOwnerGeneration: Long,
        expectedHandoverGeneration: String,
        expectedDurableOwner: String,
        fromRevision: String,
        toRevision: String,
    ): Boolean {
        if (fromRevision == toRevision) return false
        val currentClient = synchronized(lock) {
            if (closed || openGeneration != expectedOwnerGeneration) return@synchronized null
            val installed = activePackage ?: return@synchronized null
            if (installed.manifest.sourceId.value != sourceId ||
                installed.packageSha256 != packageSha256 ||
                installed.effectiveGrantFingerprint != expectedEffectiveGrantFingerprint ||
                !isPackageTrusted(installed)
            ) return@synchronized null
            client
        } ?: return false
        if (!currentClient.hasCurrentHandover ||
            (currentClient.handoverGeneration != null && currentClient.handoverGeneration != expectedHandoverGeneration) ||
            currentClient.durableOwner != expectedDurableOwner
        ) return false
        return synchronized(lock) {
            if (closed || openGeneration != expectedOwnerGeneration) return@synchronized false
            val installed = activePackage ?: return@synchronized false
            if (installed.manifest.sourceId.value != sourceId ||
                installed.packageSha256 != packageSha256 ||
                installed.effectiveGrantFingerprint != expectedEffectiveGrantFingerprint ||
                !isPackageTrusted(installed) ||
                client !== currentClient
            ) return@synchronized false
            if (currentClient.credentialStorageRevision != fromRevision) return@synchronized false
            currentClient.rebindPromotedRevision(fromRevision, toRevision)
            currentClient.credentialStorageRevision == toRevision
        }
    }


    fun closeActiveClient() {
        val (activeClient, invalidated) = synchronized(lock) {
            checkOpen()
            openGeneration += 1
            val previous = client
            client = null
            activePackage = null
            val pending = opening
            opening = null
            requestedPackageSha256 = null
            previous to pending
        }
        invalidated?.completion?.complete(PendingOpenOutcome.UNAVAILABLE)
        activeClient?.close()
        discardStalePreparations()
    }

    override fun close() {
        val (activeClient, invalidated) = synchronized(lock) {
            if (closed) return
            closed = true
            openGeneration += 1
            val previous = client
            client = null
            activePackage = null
            val pending = opening
            opening = null
            requestedPackageSha256 = null
            previous to pending
        }
        invalidated?.completion?.complete(PendingOpenOutcome.UNAVAILABLE)
        activeClient?.close()
        discardStalePreparations()
    }

    private fun checkOpen() {
        check(!closed) { "Source flow is closed" }
    }

    companion object {
        fun extensionClientFactory(
            context: android.content.Context,
            directActionTokens: DirectActionTokenRegistry,
            nativeReadLease: suspend (VerifiedHxpPackage, org.tsuyomi.source.extensionmanager.SourcePolicyNativeReadOperation, String, SourceChapter?) -> org.tsuyomi.source.extensionmanager.SourceReadLease = { _, _, _, _ ->
                throw org.tsuyomi.source.extensionmanager.SourceProjectionException(org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.UNSUPPORTED)
            },
            favoriteWriteAdmission: suspend (VerifiedHxpPackage, org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease) -> Unit = { _, _ ->
                throw org.tsuyomi.source.extensionmanager.SourceProjectionException(org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.UNSUPPORTED)
            },
        ): suspend (VerifiedHxpPackage) -> SourceFlowSession = { packageInfo ->
            var cleanupOwner: SourceFlowSession? = null
            try {
                withContext(Dispatchers.IO) {
                    val handoverGeneration = SourceGatewayFactory.ownerGeneration(context, packageInfo)
                        ?: throw org.tsuyomi.core.security.CredentialStorageException(org.tsuyomi.core.security.CredentialStorageError.UNAVAILABLE)
                    val credentialAuthority = if (packageInfo.sourcePolicy == null) "legacy" else SourceGatewayFactory.searchCredentialAuthority(context, packageInfo)
                    val credentialRevision = SourceGatewayFactory.credentialStorageRevision(context, packageInfo)
                    val (native, verifiedGet) = Phase2SourceGateway.createSession(context, packageInfo, directActionTokens)
                    ExtensionSourceFlowSession(
                        credentialAuthority = credentialAuthority,
                        credentialStorageRevision = credentialRevision,
                        durableIdentity = { SourceGatewayFactory.durableOwner(context, packageInfo) },
                        handoverGeneration = handoverGeneration,
                        handoverCurrent = { SourceGatewayFactory.ownerGeneration(context, packageInfo) == handoverGeneration },
                        delegate = SourceExtensionClient.open(
                            packageInfo,
                            native,
                            verifiedGet,
                            verifiedGetAllowed = { SourceGatewayFactory.verifiedGetAllowed(context, packageInfo) },
                            onVerifiedGetChallenge = { SourceGatewayFactory.revokeExplicitForegroundVerification(context, packageInfo) },
                            nativeReadLease = { operation, book, chapter -> nativeReadLease(packageInfo, operation, book, chapter) },
                            favoriteWriteAdmission = { lease -> favoriteWriteAdmission(packageInfo, lease) },
                        ),
                        verifiedPageClient = { snapshot ->
                            SourceExtensionClient.open(
                                packageInfo,
                                Phase2SourceGateway.createVerifiedPage(
                                    context = context,
                                    packageInfo = packageInfo,
                                    snapshot = snapshot,
                                    directActionTokens = directActionTokens,
                                ),
                                nativeReadLease = { operation, book, chapter -> nativeReadLease(packageInfo, operation, book, chapter) },
                                favoriteWriteAdmission = { lease -> favoriteWriteAdmission(packageInfo, lease) },
                            )
                        },
                    ).also { session ->
                        cleanupOwner = session
                        if (SourceGatewayFactory.credentialStorageRevision(context, packageInfo) != credentialRevision ||
                            (packageInfo.sourcePolicy != null && SourceGatewayFactory.searchCredentialAuthority(context, packageInfo) != credentialAuthority)) {
                            throw CancellationException("Source credentials changed while opening")
                        }
                    }
                }
            } catch (failure: Throwable) {
                // Cancellation may discard the IO result before the session owner receives it.
                cleanupOwner?.closeAndAwait()
                throw failure
            }
        }
    }
}
