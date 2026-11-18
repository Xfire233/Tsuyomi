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
import kotlinx.coroutines.withContext
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor
import org.tsuyomi.shared.sourcecontract.SourceSearchRequest
import org.tsuyomi.shared.sourcecontract.SourceSearchPage
import org.tsuyomi.source.extensionmanager.PausedSourceSearch
import org.tsuyomi.source.extensionmanager.SourceExtensionClient
import org.tsuyomi.source.extensionmanager.SourceFailureCodeV1
import org.tsuyomi.source.extensionmanager.SourcePolicyNativeReadOperation
import org.tsuyomi.source.extensionmanager.SourceProjectionException
import org.tsuyomi.source.extensionmanager.SourceReadLease
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** Injectable production seam: no foreground session is borrowed or closed by aggregate search. */
internal interface SourceSearchSessionProvider {
    suspend fun installed(): List<VerifiedHxpPackage>
    suspend fun evidence(sourceId: String): UpdateSource?
    suspend fun retainedEvidence(sourceId: String): UpdateSource? = evidence(sourceId)
    suspend fun sourceEnabled(sourceId: String): Boolean = true
    suspend fun unavailableReason(sourceId: String): String? = if (evidence(sourceId) == null) "来源不可用或未受信任" else null
    /** Advisory IO preflight only; never authorizes durable publication. */
    fun cacheAuthorityMatches(source: UpdateSource): Boolean
    /** Guards the actual non-suspending replacement after staging with the captured authority. */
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
    suspend fun resume(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): SourceSearchPage
}

internal class InstalledSourceSearchSessionProvider(
    context: Context,
    private val library: RoomLibraryRepository,
    private val installer: SourceInstallController,
) : SourceSearchSessionProvider {
    private val context = context.applicationContext
    private val runtime by lazy { UpdateSourceRuntime(this.context, library, SourceGatewayFactory::searchCredentialAuthority) }
    private val sessionGeneration = AtomicLong()
    private val normalizedStore by lazy { NormalizedSourceStore(this.context) }

    override suspend fun installed(): List<VerifiedHxpPackage> = installer.trustedInstalledSources()
    override fun decorateSummaries(
        source: UpdateSource,
        items: List<org.tsuyomi.shared.sourcecontract.SourceBookSummary>,
    ): List<org.tsuyomi.shared.sourcecontract.SourceBookSummary> {
        if (items.isEmpty()) return items
        val owner = SourceGatewayFactory.durableOwner(context, source.packageInfo)
        return items.map { normalizedStore.bookWithPersistedCover(it, owner) }
    }
    override suspend fun evidence(sourceId: String): UpdateSource? = withContext(Dispatchers.IO) { runtime.currentSource(sourceId) }
    override suspend fun sourceEnabled(sourceId: String): Boolean = withContext(Dispatchers.IO) {
        library.sourceRemotePolicy(sourceId)?.sourceEnabled != false
    }
    override suspend fun retainedEvidence(sourceId: String): UpdateSource? = withContext(Dispatchers.IO) {
        runtime.currentSource(sourceId, requireEnabled = false)
    }
    override suspend fun unavailableReason(sourceId: String): String? = withContext(Dispatchers.IO) {
        when (val status = runtime.sourceStatus(sourceId)) {
            is UpdateSourceStatus.Ready -> null
            is UpdateSourceStatus.Unavailable -> if (status.reason == "source-disabled") "来源已停用，请在已安装来源中启用" else "来源不可用或未受信任"
        }
    }
    override suspend fun isCurrent(source: UpdateSource): Boolean {
        val current = evidence(source.lease.sourceId) ?: return false
        currentCoroutineContext().ensureActive()
        return current.lease == source.lease && current.packageInfo.packageSha256 == source.packageInfo.packageSha256 &&
            current.packageInfo.effectiveGrantFingerprint == source.packageInfo.effectiveGrantFingerprint
    }
    override fun cacheAuthorityMatches(source: UpdateSource): Boolean = kotlinx.coroutines.runBlocking {
        isCurrent(source)
    }
    override suspend fun publishCache(source: UpdateSource, commit: () -> Unit) {
        SourceGatewayFactory.withSourcePublication(context) {
            if (!isCurrent(source)) throw CancellationException("Search cache source retired")
            library.withSourceEnabledRevision(source.lease.sourceId, source.lease.sourceEnabledRevision) {
                withContext(Dispatchers.Main.immediate) {
                    SourceGatewayFactory.withSourceCredentialPublication(context) {
                        if (SourceGatewayFactory.searchCredentialAuthority(context, source.packageInfo) != source.lease.credentialRevision ||
                            SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo) != source.lease.credentialStorageRevision)
                            throw CancellationException("Search cache credentials retired")
                        commit()
                    }
                }
            }
        }
    }
    override suspend fun covers(source: UpdateSource): Pair<SourceCoverCache, SourceCoverCacheState>? = withContext(Dispatchers.IO) {
        suspend fun current(): Boolean {
            val retained = retainedEvidence(source.lease.sourceId) ?: return false
            return retained.lease.copy(sourceEnabledRevision = source.lease.sourceEnabledRevision) == source.lease &&
                retained.packageInfo.packageSha256 == source.packageInfo.packageSha256 &&
                retained.packageInfo.effectiveGrantFingerprint == source.packageInfo.effectiveGrantFingerprint
        }
        if (!current()) return@withContext null
        val storageRevision = SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo)
        val storageCurrent = { SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo) == storageRevision }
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
                if (!isCurrent(source)) throw CancellationException("Search source lease retired")
                val closed = AtomicBoolean(false)
                val generation = sessionGeneration.incrementAndGet()
                val credentialStorageRevision = SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo)
                val admitAuthority: suspend () -> Unit = {
                    withContext(Dispatchers.IO) {
                        currentCoroutineContext().ensureActive()
                        if (closed.get() || !isCurrent(source) ||
                            SourceGatewayFactory.credentialStorageRevision(context, source.packageInfo) != credentialStorageRevision || closed.get()
                        ) throw CancellationException("Search source lease retired")
                    }
                }
                admitAuthority()
                val grant = source.packageInfo.effectiveGrantFingerprint
                var nativeLease: SourceReadLease? = null
                val tokens = DirectActionTokenRegistry()
                val (native, verifiedGet) = Phase2SourceGateway.createSession(context, source.packageInfo, tokens)
                val client = SourceExtensionClient.open(source.packageInfo, native, verifiedGet, searchAdmission = { request ->
                    if (request.sourceId != source.lease.sourceId) throw CancellationException("Search source lease retired")
                    admitAuthority()
                    admission(request)
                    admitAuthority()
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
                }.also {
                    opened = it
                    admitAuthority()
                }
            }
        } catch (failure: Throwable) {
            // Includes cancellation while dispatching the newly opened IO client back to its caller.
            opened?.close()
            throw failure
        }
    }
}
