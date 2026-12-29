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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.tsuyomi.core.media.api.CoverMediaFetcher
import org.tsuyomi.core.media.api.CoverMediaPayload
import org.tsuyomi.core.media.api.CoverPresentationKey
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
        val installation: VerifiedHxpPackage,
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
            installation = packageInfo,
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
            if (currentNativeRevision != nativeCredentialRevision)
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
            override fun checkCurrent() = requireCurrentAuthority()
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
                val resource = if (reference is SourceMediaReference.Chapter || reference is SourceMediaReference.Forum)
                    ReaderResourceRef.RemoteHttps(request.transportUrl, request.purpose) else null
                fun admitReference() {
                    requireCurrentOwner()
                    when (reference) {
                        is SourceMediaReference.Cover -> require(reference.coverUrl == request.transportUrl && reference.canonicalReferrer == request.referrerUrl && reference.coverPurpose == request.purpose)
                        is SourceMediaReference.Chapter -> {
                            reference.admission()
                            require(reference.document.identity.contentId == reference.chapter.chapterId && reference.chapter.url == request.referrerUrl &&
                                reference.document.blocks.any { root -> root.nestedBlocks().any { block ->
                                    block is ReaderBlock.Image && block.resource == resource
                                } })
                        }
                        is SourceMediaReference.Forum -> {
                            reference.admission()
                            require(reference.canonicalReferrer == request.referrerUrl &&
                                reference.image.resource == resource)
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
                    override fun checkCurrent() {
                        admitReference()
                        requireCurrentAuthority()
                    }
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
                                        admitReference()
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

/** Intern one opaque UI lifetime per retained reference. Retirement drops the token. */
internal class CoverPresentations<K : Any>(private val limit: Int) {
    private val keys = LinkedHashMap<K, CoverPresentationKey>(16, 0.75f, true)

    fun key(reference: K, visible: Set<K>): CoverPresentationKey {
        keys[reference]?.let { return it }
        return CoverPresentationKey().also {
            keys[reference] = it
            trim(visible)
        }
    }

    fun trim(visible: Set<K>) {
        if (keys.size <= limit + visible.size) return
        val entries = keys.keys.iterator()
        while (keys.size > limit + visible.size && entries.hasNext()) {
            if (entries.next() !in visible) entries.remove()
        }
    }

    fun removeWhere(matches: (K) -> Boolean) { keys.keys.removeAll(matches) }
    fun clear() = keys.clear()
}

/**
 * Route-owner presentation state for source covers. Composables report visibility and render this
 * state only; they never own repository flows. Recent ready bitmaps remain renderable while a
 * lifecycle restart or recycled item revalidates the same credential-bound request.
 */
internal class SourceCoverPresenter(
    private val presentations: CoverPresentations<RequestKey> = CoverPresentations(MAX_RETAINED_SOURCE_COVERS),
) : Closeable {
    internal data class RequestKey(
        val identity: BookIdentity,
        val transportUrl: String,
        val referrerUrl: String?,
        val purpose: MediaPurpose,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Any()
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
        while (true) {
            val cancelledJobs = synchronized(lock) {
                if (this.repository === repository && this.sourceId == sourceId &&
                    this.packageRevision == packageRevision && this.credentialRevision == credentialRevision
                ) return
                if (jobs.isEmpty()) {
                    // Initial attachment starts the read for the reference already on screen.
                    // Only leaving a bound partition retires that display lifetime.
                    if (this.repository != null) presentations.clear()
                    retainedOrder.clear()
                    states = emptyMap()
                    this.repository = repository
                    this.sourceId = sourceId
                    this.packageRevision = packageRevision
                    this.credentialRevision = credentialRevision
                    visibleBooks.forEach { (key, book) -> if (visibleCounts.containsKey(key)) startLocked(key, book) }
                    return
                }
                jobs.values.toList().also { jobs.clear() }
            }
            cancelledJobs.forEach(Job::cancel)
        }
    }

    fun setVisible(book: SourceBookSummary, visible: Boolean) {
        val key = book.requestKey() ?: return
        val jobToCancel = synchronized(lock) {
            if (!visible) {
                val nextCount = (visibleCounts[key] ?: 1) - 1
                if (nextCount > 0) {
                    visibleCounts[key] = nextCount
                    null
                } else {
                    visibleCounts.remove(key)
                    visibleBooks.remove(key)
                    presentations.trim(visibleCounts.keys)
                    val job = jobs.remove(key)
                    // Loading belongs to the live subscription, not the retained reference.
                    if (states[key] is CoverUiState.Loading) {
                        states = states - key
                        retainedOrder.remove(key)
                    }
                    trimRetainedStatesLocked()
                    job
                }
            } else {
                val previousCount = visibleCounts[key] ?: 0
                visibleCounts[key] = previousCount + 1
                visibleBooks[key] = book
                retainedOrder.remove(key)
                retainedOrder += key
                val state = states[key]
                if (previousCount == 0 || state !is CoverUiState.Ready && state !is CoverUiState.StaleReady && jobs[key]?.isActive != true) {
                    startLocked(key, book)
                }
                null
            }
        }
        jobToCancel?.cancel()
    }

    fun retryFailedVisible() {
        synchronized(lock) {
            visibleBooks.forEach { (key, book) ->
                if ((visibleCounts[key] ?: 0) > 0 && states[key] !is CoverUiState.Ready &&
                    jobs[key]?.isActive != true) startLocked(key, book)
            }
        }
    }

    fun state(book: SourceBookSummary): CoverUiState {
        val key = book.requestKey() ?: return CoverUiState.Absent(FallbackSpec(book.title, book.identity.sourceId))
        synchronized(lock) {
            // Share the observation, not the title supplied by whichever route started it.
            fun fallback() = FallbackSpec(book.title, book.identity.sourceId,
                presentations.key(key, visibleCounts.keys))
            return when (val state = states[key]) {
                null -> {
                    val spec = fallback()
                    cachedReadyLocked(key, book, spec) ?: CoverUiState.Fallback(spec)
                }
                is CoverUiState.Ready, is CoverUiState.StaleReady -> if (repository?.canDisplay() == true) state
                    else CoverUiState.Fallback(FallbackSpec(book.title, book.identity.sourceId))
                is CoverUiState.Loading -> state.copy(fallback = fallback())
                is CoverUiState.Failed -> state.copy(fallback = fallback())
                is CoverUiState.Absent -> CoverUiState.Absent(fallback())
                is CoverUiState.Fallback -> CoverUiState.Fallback(fallback())
            }
        }
    }

    private fun cachedReadyLocked(key: RequestKey, book: SourceBookSummary, fallback: FallbackSpec): CoverUiState.Ready? {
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

    private fun startLocked(key: RequestKey, book: SourceBookSummary) {
        if (jobs[key]?.isActive == true) return
        val activeRepository = repository
        val activeSourceId = sourceId
        val activePackageRevision = packageRevision
        val activeCredentialRevision = credentialRevision
        val fallback = FallbackSpec(book.title, book.identity.sourceId)
        if (activeRepository == null || activeSourceId != book.identity.sourceId ||
            activePackageRevision == null || activeCredentialRevision == null
        ) {
            retainLocked(key, CoverUiState.Fallback(fallback))
            return
        }
        val request = buildCoverRequest(key, book, activeSourceId, activePackageRevision, activeCredentialRevision, fallback)
        val retained = states[key]
        if (retained !is CoverUiState.Ready && retained !is CoverUiState.StaleReady) {
            runCatching { activeRepository.cached(request) }.getOrNull()?.let { retainLocked(key, it) }
        }
        val requestJob = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            activeRepository.observe(request).collect { next ->
                synchronized(lock) {
                    if (jobs[key] === owner && owner.isActive) {
                        retainLocked(key, preserveRenderableCover(states[key], next))
                    }
                }
            }
        }
        jobs[key] = requestJob
        requestJob.start()
    }

    private fun retainLocked(key: RequestKey, state: CoverUiState) {
        if (states[key] != state) states = states + (key to state)
        retainedOrder.remove(key)
        retainedOrder += key
        trimRetainedStatesLocked()
    }

    private fun trimRetainedStatesLocked() {
        while (states.size > MAX_RETAINED_SOURCE_COVERS) {
            val victim = retainedOrder.firstOrNull { it !in visibleCounts } ?: return
            retainedOrder.remove(victim)
            states = states - victim
        }
    }


    override fun close() {
        scope.cancel()
        synchronized(lock) {
            jobs.clear()
            visibleCounts.clear()
            visibleBooks.clear()
            retainedOrder.clear()
            presentations.clear()
            states = emptyMap()
        }
    }

    internal companion object {
        private fun SourceBookSummary.requestKey(): RequestKey? = coverUrl
            ?.takeIf(String::isNotBlank)
            ?.let { RequestKey(identity, it, canonicalUrl, coverPurpose) }

        fun initialFallback(book: SourceBookSummary, presentations: CoverPresentations<RequestKey>?) =
            CoverUiState.Fallback(FallbackSpec(book.title, book.identity.sourceId, book.requestKey()?.let {
                presentations?.key(it, emptySet())
            }))

        const val SOURCE_COVER_WIDTH_PX = 320
        const val SOURCE_COVER_HEIGHT_PX = 448
        const val MAX_RETAINED_SOURCE_COVERS = 48
    }
}

internal fun preserveRenderableCover(previous: CoverUiState?, next: CoverUiState): CoverUiState = when {
    next is CoverUiState.Loading && previous is CoverUiState.Ready ->
        CoverUiState.StaleReady(previous.bitmap, "route-retained")
    next is CoverUiState.Loading && previous is CoverUiState.StaleReady -> previous
    next is CoverUiState.Loading && (previous is CoverUiState.Failed || previous is CoverUiState.Fallback ||
        previous is CoverUiState.Absent || previous is CoverUiState.Loading && previous.retryingJacket) ->
        next.copy(retryingJacket = true)
    next is CoverUiState.Failed && previous is CoverUiState.Ready ->
        CoverUiState.StaleReady(previous.bitmap, "reload-failed")
    next is CoverUiState.Failed && previous is CoverUiState.StaleReady -> previous
    else -> next
}