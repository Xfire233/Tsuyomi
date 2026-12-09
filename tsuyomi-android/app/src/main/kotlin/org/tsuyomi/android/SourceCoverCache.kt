/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.tsuyomi.core.media.api.CoverMediaFetcher
import org.tsuyomi.core.media.api.CoverMediaPayload
import org.tsuyomi.core.media.api.CoverRepository
import org.tsuyomi.core.media.api.CoverRepositoryFactory
import org.tsuyomi.core.media.api.CoverRequest
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.core.media.api.SourceMediaReference
import org.tsuyomi.source.extensionmanager.SourceMediaOwner
import org.tsuyomi.source.extensionmanager.SourceReadLease
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.nestedBlocks
import org.tsuyomi.shared.sourcecontract.MediaPurpose
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The display-facing identity of one bounded cover-cache partition. None of its fields contains
 * credentials or fetched media bytes.
 */
internal data class SourceCoverCacheState(
    val repository: CoverRepository?,
    val sourceId: String?,
    val packageRevision: String?,
    val credentialRevision: String?,
) {
    companion object {
        val Empty = SourceCoverCacheState(null, null, null, null)
    }
}

/**
 * Keeps the current source's cover repository alive for the activity's source runtime. The
 * repository itself owns bounded memory and disk caches; this owner retains at most one partition.
 */
internal class SourceCoverCache(
    private val context: Context,
    private val isPackageTrusted: (VerifiedHxpPackage) -> Boolean = OfficialRepositoryConfiguration.admission(context),
    private val admission: suspend () -> Unit = {},
    private val publicationAdmission: () -> Unit = {},
    private val credentialAuthority: String? = null,
    private val sourceSession: (VerifiedHxpPackage) -> SourceFlowSession? = { null },
    private val sourceLease: (suspend (VerifiedHxpPackage, SourceFlowSession?) -> SourceReadLease)? = null,
    private val sourceCurrent: ((VerifiedHxpPackage, SourceFlowSession?) -> (() -> Boolean))? = null,
    private val library: org.tsuyomi.core.database.RoomLibraryRepository =
        (context.applicationContext as TsuyomiApplication).libraryRepository,
) {
    private data class Partition(
        val sourceId: String,
        val packageRevision: String,
        val credentialRevision: String,
        val nativeCredentialRevision: String,
    )

    private val directActionTokens = DirectActionTokenRegistry()
    @Volatile
    private var activePartition: Partition? = null
    private var stateListener: ((SourceCoverCacheState) -> Unit)? = null
    private var activeState = SourceCoverCacheState.Empty
        set(value) {
            field = value
            stateListener?.invoke(value)
        }
    private var activeSession: SourceFlowSession? = null
    private var activeOwnerGeneration = -1L
    private var activeRetirement = -1L
    private var generation = 0L

    /** The activity flow follows repository replacement/retirement, not a route's remembered snapshot. */
    fun setStateListener(listener: (SourceCoverCacheState) -> Unit) {
        stateListener = listener
        listener(activeState)
    }

    /** Resolves only an admitted active archive; absence is a real authority boundary. */
    fun resolve(packageInfo: VerifiedHxpPackage?, capturedCredentialPartition: String? = null,
        ownerGeneration: Long = 0L, retirement: Long = 0L): SourceCoverCacheState {
        if (packageInfo == null || !isPackageTrusted(packageInfo) || !SourceGatewayFactory.canUseOwner(context, packageInfo)) {
            clear()
            return activeState
        }
        val durableOwner: String
        val nativeCredentialRevision: String
        try {
            durableOwner = SourceGatewayFactory.durableOwner(context, packageInfo)
            nativeCredentialRevision = SourceGatewayFactory.credentialStorageRevision(context, packageInfo)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            clear()
            return activeState
        }
        val credentialRevision = capturedCredentialPartition ?: durableOwner
        val partition = Partition(
            sourceId = packageInfo.manifest.sourceId.value,
            packageRevision = packageInfo.packageSha256,
            credentialRevision = credentialRevision,
            nativeCredentialRevision = nativeCredentialRevision,
        )
        val capturedSession = sourceSession(packageInfo)
        val capturedClient = capturedSession?.projections
        if (partition == activePartition && capturedSession === activeSession &&
            activeOwnerGeneration == ownerGeneration && activeRetirement == retirement) return activeState
        val current = sourceCurrent?.invoke(packageInfo, capturedSession)
        val capturedGeneration = ++generation
        val gateway = try {
            Phase2SourceGateway.create(context, packageInfo, directActionTokens)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            clear()
            return activeState
        }
        val grant = SourceGatewayFactory.networkGrant(packageInfo)
        fun requireCurrentOwner() {
            if (activePartition !== partition || generation != capturedGeneration || current?.invoke() == false)
                throw CancellationException("Source media owner retired")
        }
        fun requireCurrentAuthority() {
            requireCurrentOwner()
            if (!isPackageTrusted(packageInfo)) throw CancellationException("Source media trust retired")
            val currentNativeRevision = try {
                SourceGatewayFactory.credentialStorageRevision(context, packageInfo)
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                throw CancellationException("Source media credentials retired")
            }
            if (!SourceGatewayFactory.canUseOwner(context, packageInfo) ||
                currentNativeRevision != nativeCredentialRevision)
                throw CancellationException("Source media credentials retired")
        }
        suspend fun admitOwner() {
            admission()
            withContext(Dispatchers.IO) { requireCurrentAuthority() }
        }
        suspend fun admitOptionRevision(revision: Long) {
            val options = library.sourceRemotePolicy(partition.sourceId)
            if (options?.sourceEnabled == false || (options?.sourceEnabledRevision ?: 0L) != revision)
                throw SourceOptionRetired("source-disabled")
        }
        suspend fun captureOptionAdmission(): suspend () -> Unit {
            val revision = library.sourceRemotePolicy(partition.sourceId)?.sourceEnabledRevision ?: 0L
            // Capture while preparing local reads too, but reject only if this request needs HTTP.
            return { admitOptionRevision(revision) }
        }
        suspend fun captureMediaOwner(): SourceMediaOwner {
            admitOwner()
            val lease = (if (capturedClient != null) sourceLease?.invoke(packageInfo, capturedSession) else null) ?: SourceReadLease(partition.sourceId,
                partition.packageRevision, requireNotNull(packageInfo.effectiveGrantFingerprint),
                capturedGeneration, capturedGeneration,
                try {
                    SourceGatewayFactory.searchCredentialAuthority(context, packageInfo)
                } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                    throw CancellationException("Source media credentials retired")
                }, ::admitOwner)
            return capturedClient?.mediaOwner(lease) ?: SourceMediaOwner.capture(packageInfo, gateway, grant, lease)
        }
        val fetcher = object : CoverMediaFetcher, java.io.Closeable {
            override fun checkCurrent() = requireCurrentOwner()
            override suspend fun admit() = admitOwner()
            override suspend fun fetch(url: String, referrerUrl: String?): CoverMediaPayload {
                val admitOptions = captureOptionAdmission()
                val admitNetwork: suspend () -> Unit = { admitOwner(); admitOptions() }
                admitNetwork()
                val payload = gateway.fetchSourceMedia(grant, url, referrerUrl, null, admitNetwork)
                admitNetwork()
                return CoverMediaPayload(payload.bytes, payload.contentType)
            }
            override fun prepare(request: CoverRequest): CoverMediaFetcher {
                val reference = request.sourceReference
                require(request.purpose != MediaPurpose.PUBLIC || reference != null) { "Public media requires observed lineage" }
                val book = when (reference) {
                    is SourceMediaReference.Cover -> BookIdentity.Remote(reference.sourceId, reference.remoteBookId)
                    is SourceMediaReference.Chapter -> reference.document.identity.book as? BookIdentity.Remote
                    is SourceMediaReference.Forum -> BookIdentity.Remote(reference.sourceId, reference.remoteBookId)
                    null -> null
                }
                val chapter = (reference as? SourceMediaReference.Chapter)?.chapter
                fun admitReference() {
                    requireCurrentOwner()
                    when (reference) {
                        is SourceMediaReference.Cover -> require(reference.coverUrl == request.transportUrl && reference.canonicalReferrer == request.referrerUrl && reference.coverPurpose == request.purpose)
                        is SourceMediaReference.Chapter -> {
                            reference.admission()
                            require(reference.document.identity.contentId == reference.chapter.chapterId && reference.chapter.url == request.referrerUrl &&
                                reference.document.blocks.any { root -> root.nestedBlocks().any { block ->
                                    block is ReaderBlock.Image && block.resource == ReaderResourceRef.RemoteHttps(request.transportUrl, request.purpose)
                                } })
                        }
                        is SourceMediaReference.Forum -> {
                            reference.admission()
                            require(reference.canonicalReferrer == request.referrerUrl &&
                                reference.image.resource == ReaderResourceRef.RemoteHttps(request.transportUrl, request.purpose))
                        }
                        null -> Unit // No native permission; the ordinary protected-referrer guard still applies.
                    }
                    require(book == null || book.sourceId == partition.sourceId)
                }
                return object : CoverMediaFetcher {
                    private val preparation = Mutex()
                    @Volatile private var networkAdmission: (suspend () -> Unit)? = null
                    @Volatile private var networkUsed = false
                    private var optionRevision = 0L
                    private val inheritedNetworkAdmission = when (reference) {
                        is SourceMediaReference.Chapter -> reference.networkAdmission
                        is SourceMediaReference.Forum -> reference.networkAdmission
                        else -> null
                    }
                    private suspend fun prepareAdmission(): suspend () -> Unit = networkAdmission ?: preparation.withLock {
                        networkAdmission ?: run {
                            val revision = library.sourceRemotePolicy(partition.sourceId)?.sourceEnabledRevision ?: 0L
                            optionRevision = revision
                            val gate: suspend () -> Unit = { admitOptionRevision(revision) }
                            networkAdmission = gate
                            gate
                        }
                    }
                    override val ownerIdentity: Any = reference ?: this
                    override fun checkCurrent() = admitReference()
                    override suspend fun admit() {
                        admitReference()
                        val admitOptions = prepareAdmission()
                        admitOwner()
                        if (networkUsed) inheritedNetworkAdmission?.invoke()
                        if (networkUsed) admitOptions()
                        admitReference()
                    }
                    override suspend fun admitPublication(action: () -> Unit) {
                        SourceGatewayFactory.withSourcePublication(context) {
                            admit()
                            val publish: suspend () -> Unit = {
                                withContext(Dispatchers.Main.immediate) {
                                    SourceGatewayFactory.withSourceCredentialPublication(context) {
                                        requireCurrentAuthority()
                                        publicationAdmission()
                                        checkCurrent()
                                        action()
                                    }
                                }
                            }
                            if (networkUsed) library.withSourceEnabledRevision(partition.sourceId, optionRevision, publish)
                            else publish()
                        }
                    }
                    override suspend fun fetch(url: String, referrerUrl: String?): CoverMediaPayload {
                        admit()
                        require(url == request.transportUrl && referrerUrl == request.referrerUrl)
                        networkUsed = true
                        val admitNetwork: suspend () -> Unit = { admit() }
                        admitNetwork()
                        val payload = if (request.purpose == MediaPurpose.PUBLIC) {
                            gateway.fetchPublicMedia(grant, url, admitNetwork)
                        } else if (book != null && packageInfo.sourcePolicy != null && referrerUrl != null) {
                            captureMediaOwner().fetch(book, chapter, url, referrerUrl, admitNetwork)
                        } else gateway.fetchSourceMedia(grant, url, referrerUrl, null, admitNetwork)
                        admitNetwork()
                        return CoverMediaPayload(payload.bytes, payload.contentType)
                    }
                }
            }
            override fun close() = gateway.close()
        }
        val network = packageInfo.manifest.capabilities.network
        activePartition = null
        activeState.repository?.close()
        activeState = SourceCoverCacheState.Empty
        val repository = try {
            CoverRepositoryFactory.migrateOwnedBytes(context, partition.sourceId, partition.packageRevision,
                SourceGatewayFactory.legacyMediaCredentialRevision(context, packageInfo), durableOwner)
            CoverRepositoryFactory.create(
                context = context,
                origins = network.origins,
                maxResponseBytes = network.maxResponseBytes,
                sourceId = partition.sourceId,
                packageRevision = partition.packageRevision,
                credentialRevision = partition.credentialRevision,
                mediaFetcher = fetcher,
                durableOwner = durableOwner,
            )
        } catch (error: Throwable) {
            gateway.close()
            throw error
        }
        activePartition = partition
        activeSession = capturedSession
        activeOwnerGeneration = ownerGeneration
        activeRetirement = retirement
        activeState = SourceCoverCacheState(
            repository = repository,
            sourceId = partition.sourceId,
            packageRevision = partition.packageRevision,
            credentialRevision = partition.credentialRevision,
        )
        return activeState
    }

    fun clear() {
        generation++
        activeSession = null
        activePartition = null
        activeState.repository?.close()
        activeState = SourceCoverCacheState.Empty
    }
}

/**
 * Route-owner presentation state for source covers. Composables report visibility and render this
 * state only; they never own repository flows. Recent ready bitmaps remain renderable while a
 * lifecycle restart or recycled item revalidates the same credential-bound request.
 */
internal class SourceCoverPresenter : Closeable {
    private data class RequestKey(
        val identity: BookIdentity,
        val transportUrl: String,
        val referrerUrl: String?,
        val purpose: MediaPurpose,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var repository: CoverRepository? = null
    private var sourceId: String? = null
    private var packageRevision: String? = null
    private var credentialRevision: String? = null
    private val visibleCounts = mutableMapOf<RequestKey, Int>()
    private val visibleBooks = mutableMapOf<RequestKey, SourceBookSummary>()
    private val jobs = mutableMapOf<RequestKey, Job>()
    private val retainedOrder = linkedSetOf<RequestKey>()
    private var states by mutableStateOf<Map<RequestKey, CoverUiState>>(emptyMap())

    fun configure(
        repository: CoverRepository?,
        sourceId: String?,
        packageRevision: String?,
        credentialRevision: String?,
    ) {
        if (this.repository === repository && this.sourceId == sourceId &&
            this.packageRevision == packageRevision && this.credentialRevision == credentialRevision
        ) return
        jobs.values.forEach(Job::cancel)
        jobs.clear()
        retainedOrder.clear()
        states = emptyMap()
        this.repository = repository
        this.sourceId = sourceId
        this.packageRevision = packageRevision
        this.credentialRevision = credentialRevision
        visibleBooks.forEach { (key, book) -> if (visibleCounts.containsKey(key)) start(key, book) }
    }

    fun setVisible(book: SourceBookSummary, visible: Boolean) {
        val key = book.requestKey() ?: return
        if (!visible) {
            val nextCount = (visibleCounts[key] ?: 1) - 1
            if (nextCount > 0) {
                visibleCounts[key] = nextCount
            } else {
                visibleCounts.remove(key)
                visibleBooks.remove(key)
                jobs.remove(key)?.cancel()
                trimRetainedStates()
            }
            return
        }
        val previousCount = visibleCounts[key] ?: 0
        visibleCounts[key] = previousCount + 1
        visibleBooks[key] = book
        retainedOrder.remove(key)
        retainedOrder += key
        if (previousCount == 0 || states[key] !is CoverUiState.Ready && states[key] !is CoverUiState.StaleReady && jobs[key]?.isActive != true)
            start(key, book)
    }

    fun retryFailedVisible() {
        visibleBooks.forEach { (key, book) ->
            if ((visibleCounts[key] ?: 0) > 0 && states[key] !is CoverUiState.Ready &&
                jobs[key]?.isActive != true) start(key, book)
        }
    }

    fun state(book: SourceBookSummary): CoverUiState {
        val fallback = FallbackSpec(book.title, book.identity.sourceId)
        val key = book.requestKey() ?: return CoverUiState.Absent(fallback)
        states[key]?.let { return it }
        return cachedReady(key, book, fallback) ?: CoverUiState.Fallback(fallback)
    }

    private fun cachedReady(key: RequestKey, book: SourceBookSummary, fallback: FallbackSpec): CoverUiState.Ready? {
        val activeRepository = repository ?: return null
        val activeSourceId = sourceId ?: return null
        val activePackageRevision = packageRevision ?: return null
        val activeCredentialRevision = credentialRevision ?: return null
        if (activeSourceId != book.identity.sourceId) return null
        val request = buildCoverRequest(key, book, activeSourceId, activePackageRevision, activeCredentialRevision, fallback)
        return runCatching { activeRepository.cached(request) }.getOrNull()
    }

    private fun buildCoverRequest(
        key: RequestKey,
        book: SourceBookSummary,
        activeSourceId: String,
        activePackageRevision: String,
        activeCredentialRevision: String,
        fallback: FallbackSpec,
    ): CoverRequest = CoverRequest(
        sourceId = activeSourceId,
        packageRevision = activePackageRevision,
        credentialRevision = activeCredentialRevision,
        transportUrl = key.transportUrl,
        referrerUrl = key.referrerUrl,
        purpose = key.purpose,
        targetWidthPx = SOURCE_COVER_WIDTH_PX,
        targetHeightPx = SOURCE_COVER_HEIGHT_PX,
        fallback = fallback,
        sourceReference = SourceMediaReference.Cover(
            book.identity.sourceId,
            book.identity.remoteBookId,
            book.coverUrl,
            book.canonicalUrl,
            book.coverPurpose,
        ),
    )

    private fun start(key: RequestKey, book: SourceBookSummary) {
        if (jobs[key]?.isActive == true) return
        val activeRepository = repository
        val activeSourceId = sourceId
        val activePackageRevision = packageRevision
        val activeCredentialRevision = credentialRevision
        val fallback = FallbackSpec(book.title, book.identity.sourceId)
        if (activeRepository == null || activeSourceId != book.identity.sourceId ||
            activePackageRevision == null || activeCredentialRevision == null
        ) {
            retain(key, CoverUiState.Fallback(fallback))
            return
        }
        val request = buildCoverRequest(key, book, activeSourceId, activePackageRevision, activeCredentialRevision, fallback)
        if (states[key] !is CoverUiState.Ready && states[key] !is CoverUiState.StaleReady) {
            runCatching { activeRepository.cached(request) }.getOrNull()?.let { retain(key, it) }
        }
        jobs[key] = scope.launch {
            activeRepository.observe(request).collect { next -> retain(key, preserveRenderableCover(states[key], next)) }
        }
    }

    private fun retain(key: RequestKey, state: CoverUiState) {
        states = states + (key to state)
        retainedOrder.remove(key)
        retainedOrder += key
        trimRetainedStates()
    }

    private fun trimRetainedStates() {
        while (states.size > MAX_RETAINED_SOURCE_COVERS) {
            val victim = retainedOrder.firstOrNull { it !in visibleCounts } ?: return
            retainedOrder.remove(victim)
            states = states - victim
        }
    }

    private fun SourceBookSummary.requestKey(): RequestKey? = coverUrl
        ?.takeIf(String::isNotBlank)
        ?.let { RequestKey(identity, it, canonicalUrl, coverPurpose) }

    override fun close() {
        scope.cancel()
        jobs.clear()
        visibleCounts.clear()
        visibleBooks.clear()
        retainedOrder.clear()
        states = emptyMap()
    }

    internal companion object {
        const val SOURCE_COVER_WIDTH_PX = 320
        const val SOURCE_COVER_HEIGHT_PX = 448
        const val MAX_RETAINED_SOURCE_COVERS = 48
    }
}

internal fun preserveRenderableCover(previous: CoverUiState?, next: CoverUiState): CoverUiState = when {
    next is CoverUiState.Loading && previous is CoverUiState.Ready ->
        CoverUiState.StaleReady(previous.bitmap, "route-retained")
    next is CoverUiState.Loading && previous is CoverUiState.StaleReady -> previous
    next is CoverUiState.Failed && previous is CoverUiState.Ready ->
        CoverUiState.StaleReady(previous.bitmap, "reload-failed")
    next is CoverUiState.Failed && previous is CoverUiState.StaleReady -> previous
    else -> next
}