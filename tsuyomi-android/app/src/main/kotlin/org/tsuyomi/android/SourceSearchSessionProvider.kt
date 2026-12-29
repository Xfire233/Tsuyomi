/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.security.CredentialStorageException
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor
import org.tsuyomi.shared.sourcecontract.SourceSearchRequest
import org.tsuyomi.shared.sourcecontract.SourceSearchPage
import org.tsuyomi.source.extensionmanager.PausedSourceSearch
import org.tsuyomi.source.extensionmanager.PreparedPausedSearchPage
import org.tsuyomi.source.extensionmanager.SourceExtensionClient
import org.tsuyomi.source.extensionmanager.SourceFailureCodeV1
import org.tsuyomi.source.extensionmanager.SourcePolicyNativeReadOperation
import org.tsuyomi.source.extensionmanager.SourceProjectionException
import org.tsuyomi.source.extensionmanager.SourceReadLease
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** Injectable production seam: no foreground session is borrowed or closed by aggregate search. */
internal interface SourceSearchSessionProvider {
    val handoverChanges: Flow<Long> get() = emptyFlow()
    fun handoverCurrent(source: UpdateSource): Boolean = true
    fun handoverStamp(sourceId: String): String? = null
    suspend fun installed(): List<VerifiedHxpPackage>
    suspend fun installed(sourceId: String): VerifiedHxpPackage? = installed().firstOrNull { it.manifest.sourceId.value == sourceId }
    suspend fun evidence(sourceId: String): UpdateSource?
    suspend fun retainedEvidence(sourceId: String): UpdateSource? = evidence(sourceId)
    suspend fun sourceEnabled(sourceId: String): Boolean = true
    suspend fun unavailableReason(sourceId: String): String? = if (evidence(sourceId) == null) "来源不可用或未受信任" else null
    /** Final authority for in-memory admission, independent of any disk write. */
    suspend fun publishPage(source: UpdateSource, publish: () -> Unit) {
        if (!isCurrent(source)) throw CancellationException("Search page source retired")
        currentCoroutineContext().ensureActive()
        publish()
    }
    /** Saved admitted pages may be displayed for a currently disabled source, but not a retired owner. */
    suspend fun publishRetainedPage(source: UpdateSource, publish: () -> Unit) {
        if (retainedEvidence(source.lease.sourceId)?.lease != source.lease || !handoverCurrent(source))
            throw CancellationException("Saved search owner retired")
        currentCoroutineContext().ensureActive()
        publish()
    }
    /** Advisory IO preflight only; never authorizes durable publication. */
    suspend fun cacheAuthorityMatches(source: UpdateSource): Boolean = isCurrent(source)
    /** Guards the actual replacement after the search store has reserved quota on IO. */
    suspend fun publishCache(source: UpdateSource, commit: () -> Unit)
    suspend fun open(source: UpdateSource, admission: suspend (SourceSearchRequest) -> Unit): SourceSearchSession
    suspend fun covers(source: UpdateSource): Pair<SourceCoverCache, SourceCoverCacheState>?
    suspend fun isCurrent(source: UpdateSource): Boolean = evidence(source.lease.sourceId)?.lease == source.lease
    fun decorateSummaries(source: UpdateSource, items: List<org.tsuyomi.shared.sourcecontract.SourceBookSummary>): List<org.tsuyomi.shared.sourcecontract.SourceBookSummary> = items
}

internal interface SourceSearchSession : Closeable {
    suspend fun descriptor(): SourceSearchDescriptor?
    suspend fun page(request: SourceSearchRequest): SourceSearchPage
    fun paused(requestId: String): PausedSourceSearch?
    suspend fun canUseForegroundPage(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): Boolean
    suspend fun prepareForegroundPage(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): PreparedPausedSearchPage?
    suspend fun resume(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): SourceSearchPage
    suspend fun closeAndAwait() = close()
}

internal class InstalledSourceSearchSessionProvider(
    context: Context,
    private val library: RoomLibraryRepository,
    private val installer: SourceInstallController,
    private val normalizedStore: NormalizedSourceStore = NormalizedSourceStore(context.applicationContext),
) : SourceSearchSessionProvider {
    private val context = context.applicationContext
    private val runtime by lazy { UpdateSourceRuntime(this.context, library, SourceGatewayFactory::searchCredentialAuthority) }
    private val sessionGeneration = AtomicLong()
    override val handoverChanges get() = (context as TsuyomiApplication).sourceCredentials.handoverChanges
    override fun handoverStamp(sourceId: String): String = (context as TsuyomiApplication).sourceCredentials.handoverState(sourceId).generation
    override fun handoverCurrent(source: UpdateSource): Boolean =
        installer.isCurrentInstallation(source.packageInfo) && source.lease.handoverGeneration != null &&
            SourceGatewayFactory.ownerGeneration(context, source.packageInfo) == source.lease.handoverGeneration

    override suspend fun installed(): List<VerifiedHxpPackage> = installer.trustedInstalledSources()
    override suspend fun installed(sourceId: String): VerifiedHxpPackage? = installer.resolveInstalledSource(sourceId)
    override fun decorateSummaries(
        source: UpdateSource,
        items: List<org.tsuyomi.shared.sourcecontract.SourceBookSummary>,
    ): List<org.tsuyomi.shared.sourcecontract.SourceBookSummary> {
        if (items.isEmpty() || !handoverCurrent(source)) return items
        return searchStorageOrNull {
            val owner = try { SourceGatewayFactory.durableOwner(context, source.packageInfo) }
            catch (_: CredentialStorageException) { return items }
            decodeStoredValue { items.map { normalizedStore.bookWithPersistedCover(it, owner) } }
        } ?: items
    }
    override suspend fun evidence(sourceId: String): UpdateSource? = withContext(Dispatchers.IO) {
        runtime.currentSource(sourceId, preverified = installer.trustedInstalledPackage(sourceId))
    }
    override suspend fun sourceEnabled(sourceId: String): Boolean = withContext(Dispatchers.IO) {
        library.sourceRemotePolicy(sourceId)?.sourceEnabled != false
    }
    override suspend fun retainedEvidence(sourceId: String): UpdateSource? = withContext(Dispatchers.IO) {
        runtime.currentSource(sourceId, requireEnabled = false, preverified = installer.trustedInstalledPackage(sourceId))
    }
    override suspend fun unavailableReason(sourceId: String): String? = withContext(Dispatchers.IO) {
        when (val status = runtime.sourceStatus(sourceId)) {
            is UpdateSourceStatus.Ready -> null
            is UpdateSourceStatus.Unavailable -> when (status.reason) {
                "source-disabled" -> "来源已停用，请在已安装来源中启用"
                "source-reverification-required" -> "来源登录状态需要重新验证"
                else -> "来源不可用或未受信任"
            }
        }
    }
    override suspend fun isCurrent(source: UpdateSource): Boolean {
        if (!installer.isCurrentInstallation(source.packageInfo) || !handoverCurrent(source)) return false
        return withContext(Dispatchers.IO) { runtime.matchesCurrentLease(source) }
    }
    private suspend fun withCurrentSource(source: UpdateSource, publish: suspend () -> Unit) {
        SourceGatewayFactory.withSourcePublication(context) {
            if (!installer.isCurrentInstallation(source.packageInfo) || !handoverCurrent(source) ||
                !runtime.matchesCurrentLeaseWithoutPolicy(source)
            ) {
                throw CancellationException("Search source retired")
            }
            library.withSourceEnabledRevision(source.lease.sourceId, source.lease.sourceEnabledRevision, publish)
        }
    }

    private fun requireCurrentCredentials(source: UpdateSource) {
        val current = try {
            installer.isCurrentInstallation(source.packageInfo) &&
                SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo) == source.lease.credentialStorageRevision &&
                SourceGatewayFactory.searchCredentialAuthority(context, source.packageInfo) == source.lease.credentialRevision
        } catch (_: CredentialStorageException) { false }
        if (!current) throw CancellationException("Search credentials retired")
    }

    override suspend fun publishPage(source: UpdateSource, publish: () -> Unit) = withCurrentSource(source) {
        publishCredentialPage(source, publish)
    }

    override suspend fun publishRetainedPage(source: UpdateSource, publish: () -> Unit) = SourceGatewayFactory.withSourcePublication(context) {
        if (retainedEvidence(source.lease.sourceId)?.lease != source.lease) throw CancellationException("Saved search source retired")
        publishCredentialPage(source, publish)
    }

    private suspend fun publishCredentialPage(source: UpdateSource, publish: () -> Unit) {
        withContext(Dispatchers.Main.immediate) {
            val operation = currentCoroutineContext()
            SourceGatewayFactory.withSourceCredentialPublication(context) {
                requireCurrentCredentials(source)
                operation.ensureActive()
                publish()
            }
        }
    }

    override suspend fun publishCache(source: UpdateSource, commit: () -> Unit) = withCurrentSource(source) {
        // Use the same custody as browser replacement without dispatching the atomic move to Main.
        (context as TsuyomiApplication).sourceCredentials.withPublication {
            requireCurrentCredentials(source)
            currentCoroutineContext().ensureActive()
            commit()
        }
    }
    override suspend fun covers(source: UpdateSource): Pair<SourceCoverCache, SourceCoverCacheState>? = withContext(Dispatchers.IO) {
        suspend fun current(): Boolean {
            val retained = retainedEvidence(source.lease.sourceId) ?: return false
            return retained.lease.copy(
                sourceEnabledRevision = source.lease.sourceEnabledRevision,
                updateReadAuthority = source.lease.updateReadAuthority,
            ) == source.lease &&
                retained.lease.updateReadAuthority?.scope == source.lease.updateReadAuthority?.scope &&
                retained.packageInfo === source.packageInfo
        }
        if (!current()) return@withContext null
        val storageRevision = try {
            SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo)
        } catch (_: CredentialStorageException) { return@withContext null }
        val storageCurrent = {
            try { SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo) == storageRevision }
            catch (_: CredentialStorageException) { false }
        }
        val mediaPartition = if (source.packageInfo.sourcePolicy == null) source.lease.credentialRevision else
            SourceSearchStore.digest("${source.lease.credentialRevision}\u0000$storageRevision")
        val cache = SourceCoverCache(context, library = library, credentialAuthority = mediaPartition, admission = {
            if (!current() || !storageCurrent()) throw CancellationException("Search cover lease retired")
        }, publicationAdmission = {
            if (!storageCurrent()) throw CancellationException("Search cover lease retired")
        })
        val state = cache.resolve(source.packageInfo)
        if (!current() || !storageCurrent()) {
            cache.clear(); null
        } else cache to state
    }

    override suspend fun open(
        source: UpdateSource,
        admission: suspend (SourceSearchRequest) -> Unit,
    ): SourceSearchSession {
        var opened: SourceSearchSession? = null
        try {
            return withContext(Dispatchers.IO) {
                val closed = AtomicBoolean(false)
                val generation = sessionGeneration.incrementAndGet()
                val credentialStorageRevision = try {
                    SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo)
                } catch (_: CredentialStorageException) {
                    throw CancellationException("Search source lease retired")
                }
                val admitAuthority: suspend () -> Unit = {
                    withContext(Dispatchers.IO) {
                        currentCoroutineContext().ensureActive()
                        val currentRevision = try {
                            SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo)
                        } catch (_: CredentialStorageException) {
                            throw CancellationException("Search source lease retired")
                        }
                        if (closed.get() || !isCurrent(source) ||
                            currentRevision != credentialStorageRevision || closed.get()
                        ) throw CancellationException("Search source lease retired")
                    }
                }
                admitAuthority()
                val grant = source.packageInfo.effectiveGrantFingerprint
                var nativeLease: SourceReadLease? = null
                val tokens = DirectActionTokenRegistry()
                val (native, verifiedGet) = try {
                    Phase2SourceGateway.createSession(context, source.packageInfo, tokens)
                } catch (_: CredentialStorageException) {
                    throw CancellationException("Search source lease retired")
                }
                val client = SourceExtensionClient.open(
                    source.packageInfo,
                    native,
                    verifiedGet,
                    verifiedGetAllowed = { SourceGatewayFactory.verifiedGetAllowed(context, source.packageInfo) },
                    onVerifiedGetChallenge = { SourceGatewayFactory.revokeExplicitForegroundVerification(context, source.packageInfo) },
                    searchAdmission = { request ->
                        if (request.sourceId != source.lease.sourceId) throw CancellationException("Search source lease retired")
                        admitAuthority()
                        admission(request)
                }, nativeReadLease = { operation, bookId, chapter ->
                    when (operation) {
                        SourcePolicyNativeReadOperation.SEARCH, SourcePolicyNativeReadOperation.SEARCH_AUTHOR ->
                            if (bookId.isNotEmpty() || chapter != null) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                        SourcePolicyNativeReadOperation.DETAIL ->
                            if (chapter != null || bookId.length !in 1..20 || bookId[0] !in '1'..'9' || bookId.any { it !in '0'..'9' })
                                throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                        else -> throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
                    }
                    admitAuthority()
                    // Storage revisions are opaque strings, checked above; this frozen snapshot uses the session epoch.
                    // The SDK serializes search; retain one authority for the client's cursor lineage.
                    nativeLease ?: SourceReadLease(
                        sourceId = source.lease.sourceId,
                        packageSha256 = source.lease.packageSha256,
                        effectiveGrantFingerprint = grant ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED),
                        credentialRevision = generation,
                        ownerGeneration = generation,
                        credentialAuthorityHmac = source.lease.credentialRevision,
                        admission = admitAuthority,
                    ).also { nativeLease = it }
                })
                object : SourceSearchSession {
                    override suspend fun descriptor(): SourceSearchDescriptor? {
                        admitAuthority()
                        val descriptor = client.searchDescriptor()
                        admitAuthority()
                        return descriptor
                    }
                    override suspend fun page(request: SourceSearchRequest): SourceSearchPage {
                        admitAuthority()
                        val page = client.searchPage(request)
                        val decorated = withContext(Dispatchers.IO) { page.copy(items = decorateSummaries(source, page.items)) }
                        admitAuthority()
                        return decorated
                    }
                    override fun paused(requestId: String): PausedSourceSearch? = if (closed.get()) null else client.pausedSearch(requestId)
                    override suspend fun canUseForegroundPage(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): Boolean =
                        client.canUsePausedSearchPage(paused, snapshot.requestUrl, snapshot.pageUrl, snapshot.html)
                    override suspend fun prepareForegroundPage(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): PreparedPausedSearchPage? =
                        client.preparePausedSearchPage(paused, snapshot.requestUrl, snapshot.pageUrl, snapshot.html)
                    override suspend fun resume(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): SourceSearchPage {
                        admitAuthority()
                        val gateway = SourceGatewayFactory.createVerifiedPage(context, source.packageInfo, snapshot, tokens)
                        val page = client.resumeSearchPage(paused, gateway)
                        val decorated = withContext(Dispatchers.IO) { page.copy(items = decorateSummaries(source, page.items)) }
                        admitAuthority()
                        return decorated
                    }
                    override fun close() {
                        if (closed.compareAndSet(false, true)) {
                            client.close()
                        }
                    }
                    override suspend fun closeAndAwait() {
                        closed.set(true)
                        client.closeAndAwait()
                    }
                }.also {
                    opened = it
                    admitAuthority()
                }
            }
        } catch (failure: Throwable) {
            // Includes cancellation while dispatching the newly opened IO client back to its caller.
            try { opened?.closeAndAwait() } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}
