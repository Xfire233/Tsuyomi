/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.tsuyomi.core.media.api.CoverRepository
import org.tsuyomi.core.media.api.OfflineMediaReadbacks
import org.tsuyomi.core.media.api.OfflineMediaTarget
import org.tsuyomi.reader.engine.ForumReaderController
import org.tsuyomi.reader.engine.prioritizedChapterIds
import org.tsuyomi.shared.sourcecontract.ForumPageTarget
import org.tsuyomi.shared.sourcecontract.MediaPurpose
import org.tsuyomi.shared.sourcecontract.ForumEvidenceException
import java.io.Closeable
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.librarydomain.ProgressWriteResult
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.files.StorageException
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.network.SourceReadTrace
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.browse.SourceHomeFailure
import org.tsuyomi.feature.browse.SourceHomeViewState
import org.tsuyomi.feature.reader.precomputeReaderLayoutItems
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.nestedBlocks
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceHomePage

import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.RemoteOperation
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.source.extensionmanager.withSourceReadRefresh
import org.tsuyomi.source.extensionmanager.withSourceNativeReadOperation

internal class SourceFlowController(
    context: Context,
    private val library: RoomLibraryRepository,
    private val snapshotStore: SourceFlowSnapshotStore,
    remoteCapabilitySetFingerprint: (VerifiedHxpPackage) -> String,
    private val normalizedStore: NormalizedSourceStore = NormalizedSourceStore(context.applicationContext),
    directActionTokens: DirectActionTokenRegistry = DirectActionTokenRegistry(),
    openSession: (suspend (VerifiedHxpPackage) -> SourceFlowSession)? = null,
    isPackageTrusted: (VerifiedHxpPackage) -> Boolean = OfficialRepositoryConfiguration.admission(context),
) : Closeable {
    internal data class HomeCachePartition(
        val sourceId: String,
        val packageRevision: String,
        val credentialRevision: String,
        val packageInfo: VerifiedHxpPackage,
        val handoverGeneration: String,
    )
    private data class SourceSessionLease(
        val active: ActiveSourceSession,
        val client: SourceFlowSession,
        val sourceEnabledRevision: Long? = null,
    )


    internal val applicationContext: Context = context.applicationContext
    private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingChapterWrites = ConcurrentHashMap<Pair<BookIdentity.Remote, String>, Job>()
    @Volatile private var closing = false
    private val closeInitiated = java.util.concurrent.atomic.AtomicBoolean(false)

    internal data class PreloadedResumeRead(
        val authority: String,
        val savedId: String?,
        val document: ReaderDocument?,
        val sourceEnabled: Boolean?,
    )

    internal suspend fun readPreloadedResumeDocument(
        identity: BookIdentity.Remote,
        contentId: String,
        authority: String,
    ): ReaderDocument? {
        flushPendingChapterWrite(identity to contentId)
        normalizedStore.awaitDocumentWrites(identity, contentId, authority)
        return normalizedStore.readDocument(identity, contentId, authority)
    }

    internal fun hasPendingChapterWrite(key: Pair<BookIdentity.Remote, String>): Boolean =
        pendingChapterWrites.containsKey(key)

    private suspend fun flushPendingChapterWrite(key: Pair<BookIdentity.Remote, String>) {
        pendingChapterWrites[key]?.join()
    }
    internal val searchStore by lazy { SourceSearchStore(applicationContext) }
    internal fun searchProvider(installer: SourceInstallController): SourceSearchSessionProvider =
        InstalledSourceSearchSessionProvider(applicationContext, library, installer, normalizedStore)
    internal suspend fun searchDescriptor(): org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor? {
        val lease = captureSourceNetworkLease(selectedBook?.identity?.sourceId) ?: return null
        admitSourceRead(lease)
        if (lease.client is ExtensionSourceFlowSession) {
            SourceSearchDescriptorCache.get(lease.active.packageInfo)?.let { cached ->
                return cached.descriptor
            }
        }
        val descriptor = withContext(Dispatchers.IO) { lease.client.searchDescriptor() }
        admitSourceRead(lease)
        if (lease.client is ExtensionSourceFlowSession) {
            SourceSearchDescriptorCache.put(lease.active.packageInfo, descriptor)
        }
        return descriptor
    }

    /** Scheduling only; equal URLs never authorize response reuse. Each actual read is admitted again. */
    internal suspend fun independentDetailDirectoryRequests(book: SourceBookSummary): Boolean {
        val generation = selectionGeneration
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return false
        suspend fun admit() {
            admitSourceRead(lease)
            if (!matchesSelection(book, generation)) throw CancellationException("Detail hydration retired")
        }
        return try {
            admit()
            val detailUrl = withContext(Dispatchers.IO) { lease.client.detailRequestUrl(book.identity.remoteBookId) }
            admit()
            val directoryUrl = withContext(Dispatchers.IO) { lease.client.directoryRequestUrl(book.identity.remoteBookId) }
            admit()
            detailUrl != directoryUrl
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SourceException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    private var homeCachePartition: HomeCachePartition? = null
    private val sessionOwner: SourceSessionOwner = SourceSessionOwner(directActionTokens,
        openSession ?: SourceSessionOwner.extensionClientFactory(context, directActionTokens,
            nativeReadLease = { packageInfo, operation, book, chapter -> modern.nativeReadLease(packageInfo, operation, book, chapter) },
            favoriteWriteAdmission = { packageInfo, lease -> modern.admitFavoriteWrite(packageInfo, lease) }), isPackageTrusted)
    private val coverPresenter = SourceCoverPresenter()
    @Volatile private var readerMedia: SourceCoverCacheState? = null
    internal val readerMediaState get() = readerMedia
    private fun captureSourceSessionLease(sourceId: String? = null): SourceSessionLease? {
        val active = sessionOwner.active() ?: return null
        if (sourceId != null && active.packageInfo.manifest.sourceId.value != sourceId) return null
        val client = sessionOwner.clientFor(active) ?: return null
        return SourceSessionLease(active, client)
    }

    private suspend fun captureSourceNetworkLease(sourceId: String? = null): SourceSessionLease? {
        val lease = captureSourceSessionLease(sourceId) ?: return null
        val revision = sourceEnabledRevision(lease.active.packageInfo.manifest.sourceId.value)
        return lease.copy(sourceEnabledRevision = revision)
    }

    internal suspend fun sourceEnabledRevision(sourceId: String): Long =
        library.sourceRemotePolicy(sourceId)?.sourceEnabledRevision ?: 0L

    private suspend fun admitSourceRead(lease: SourceSessionLease) {
        admitSourceEnabled(lease)
        requireCurrentSourceSession(lease)
    }

    private suspend fun admitSourceEnabled(lease: SourceSessionLease) {
        currentCoroutineContext().ensureActive()
        val options = library.sourceRemotePolicy(lease.active.packageInfo.manifest.sourceId.value)
        if (options?.sourceEnabled == false || (options?.sourceEnabledRevision ?: 0L) != lease.sourceEnabledRevision)
            throw sourceDisabled()
    }

    private fun sourceDisabled() = SourceException(SourceErrorCode.EXTENSION_CANCELLED,
        SourceDiagnostic("source-disabled", "source-options", "source-disabled"))

    private fun hasCurrentSourceSessionMemory(lease: SourceSessionLease): Boolean =
        sessionOwner.clientFor(lease.active) === lease.client

    private fun hasCurrentLegacyClient(lease: SourceSessionLease): Boolean {
        if (!hasCurrentSourceSessionMemory(lease)) return false
        val capturedRevision = lease.client.credentialStorageRevision
        if (capturedRevision != null) {
            val currentRevision = try {
                SourceGatewayFactory.credentialStorageRevision(applicationContext, lease.active.packageInfo)
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                return false
            }
            if (currentRevision != capturedRevision) return false
        }
        return true
    }

    private fun hasCurrentSourceSession(lease: SourceSessionLease): Boolean =
        if (lease.active.packageInfo.sourcePolicy == null) hasCurrentLegacyClient(lease)
        else hasCurrentSourceSessionMemory(lease) && runCatching { modern.normalizedAuthority(lease.active) }.isSuccess

    // One live authority lookup per admission: comparing the result also proves session authority.
    private fun hasCurrentCacheOwner(
        sourceId: String,
        active: ActiveSourceSession?,
        lease: SourceSessionLease?,
        authority: String?,
    ): Boolean {
        if (sessionOwner.active() != active) return false
        if (lease == null) return normalizedAuthority(sourceId) == authority
        if (lease.active != active) return false
        if (lease.active.packageInfo.sourcePolicy == null)
            return hasCurrentLegacyClient(lease) && modern.normalizedAuthority(lease.active) == authority
        // Modern authority already verifies the live client's credential storage revision.
        return hasCurrentSourceSessionMemory(lease) &&
            runCatching { modern.normalizedAuthority(lease.active) == authority }.getOrDefault(false)
    }

    private fun requireCurrentSourceSessionMemory(lease: SourceSessionLease) {
        // Suspend macro scopes use memory ownership; innermost moves also take the credential gate.
        if (!hasCurrentSourceSessionMemory(lease)) throw sessionSupersededException()
    }

    private fun requireCurrentSourceSession(lease: SourceSessionLease) {
        // Validate credential ownership before entering Room; retained local reads still use this proof.
        // Network option admission is separate and belongs only to captured online reads.
        if (!hasCurrentSourceSession(lease)) throw sessionSupersededException()
    }

    internal suspend fun classifyNativeReadVerification(packageInfo: VerifiedHxpPackage,
        capability: org.tsuyomi.source.extensionmanager.SourceReadVerification, snapshot: CapturedVerifiedPage): Boolean {
        val captured = captureSourceSessionLease(packageInfo.manifest.sourceId.value) ?: return false
        if (captured.active.packageInfo.packageSha256 != packageInfo.packageSha256 ||
            captured.active.packageInfo.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) return false
        val client = captured.client.projections ?: return false
        val accepted = withContext(Dispatchers.IO) { client.classifyReadVerification(capability, snapshot.html, snapshot.pageUrl) }
        return accepted && hasCurrentSourceSession(captured)
    }

    private fun normalizedAuthority(sourceId: String): String? = sessionOwner.active()
        ?.takeIf { it.packageInfo.manifest.sourceId.value == sourceId }
        ?.let(modern::normalizedAuthority)
    internal val operationPackage: VerifiedHxpPackage?
        get() = sessionOwner.active()?.takeIf { sessionOwner.clientFor(it) != null }?.packageInfo

    internal val mediaOwnerGeneration: Long get() = sessionOwner.generation
    internal val mediaDisplayClient: SourceFlowSession? get() = sessionOwner.mediaDisplayClient
    internal val mediaRetirement: Long get() = modern.readRetirement

    internal fun sourceMediaSession(packageInfo: VerifiedHxpPackage): SourceFlowSession? =
        sessionOwner.clientForDisplayOnly(packageInfo, sessionOwner.generation)

    internal fun sourceMediaCurrent(packageInfo: VerifiedHxpPackage, captured: SourceFlowSession?): () -> Boolean {
        val generation = sessionOwner.generation
        val retirement = modern.readRetirement
        return {
            sessionOwner.generation == generation && modern.readRetirement == retirement &&
                sessionOwner.clientForDisplayOnly(packageInfo, generation) === captured
        }
    }

    internal suspend fun sourceMediaLease(packageInfo: VerifiedHxpPackage, captured: SourceFlowSession?): org.tsuyomi.source.extensionmanager.SourceReadLease {
        val current = sourceMediaCurrent(packageInfo, captured)
        return modern.sourceReadLease(packageInfo) {
            if (!current()) throw CancellationException("Source media session retired")
        }
    }

    /** Captures the live package/grant/credential owner once for a controlled-browser route. */
    internal fun controlledBrowserOwner(packageInfo: VerifiedHxpPackage): () -> Boolean {
        val captured = captureSourceSessionLease(packageInfo.manifest.sourceId.value)
        val retirement = modern.readRetirement
        return {
            captured != null && captured.active.packageInfo.packageSha256 == packageInfo.packageSha256 &&
                captured.active.packageInfo.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint &&
                modern.readRetirement == retirement && hasCurrentSourceSession(captured)
        }
    }

    internal suspend fun recognizeControlledBrowserBook(
        packageInfo: VerifiedHxpPackage,
        url: String,
        current: () -> Boolean,
    ): Boolean {
        if (!current()) return false
        val recognized = modern.recognizedBookUrlV1(packageInfo, url) ?: return false
        return current() && recognized.sourceId == packageInfo.manifest.sourceId.value && recognized.canonicalUrl == url
    }

    /** Saves via interactive custody before opening the exact native book under the resulting owner. */
    internal suspend fun openControlledBrowserBook(
        packageInfo: VerifiedHxpPackage,
        url: String,
        current: () -> Boolean,
        saveSession: suspend () -> Unit,
        navigate: () -> Unit,
    ): Boolean {
        if (!current()) return false
        saveSession()
        if (!current() || !SourceGatewayFactory.canUseOwner(applicationContext, packageInfo)) return false
        val oldSession = captureSourceSessionLease(packageInfo.manifest.sourceId.value)
        if (oldSession != null && oldSession.active.packageInfo == packageInfo && !hasCurrentSourceSession(oldSession)) {
            if (!reopenWithStoredCredentials()) return false
        } else if (open(packageInfo) in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) return false
        val recognized = modern.recognizedBookUrlV1(packageInfo, url) ?: return false
        if (!current() || recognized.sourceId != packageInfo.manifest.sourceId.value || recognized.canonicalUrl != url) return false
        val retirement = modern.readRetirement
        val captured = captureSourceNetworkLease(recognized.sourceId) ?: return false
        if (captured.active.packageInfo.packageSha256 != packageInfo.packageSha256 ||
            captured.active.packageInfo.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) return false
        fun admitted() = current() && modern.readRetirement == retirement && hasCurrentSourceSession(captured)
        if (!admitted()) return false
        val identity = BookIdentity.Remote(recognized.sourceId, recognized.remoteBookId)
        admitSourceRead(captured)
        val detail = withContext(Dispatchers.IO) {
            captured.client.detail(identity.remoteBookId, admission = { admitSourceRead(captured) })
        }
        admitSourceRead(captured)
        if (!admitted() || detail.summary.identity != identity) return false
        val canonical = modern.recognizedBookUrlV1(packageInfo, detail.summary.canonicalUrl) ?: return false
        if (!admitted() || canonical.sourceId != identity.sourceId || canonical.remoteBookId != identity.remoteBookId) return false
        prepareBook(detail.summary) {
            if (!admitted()) throw CancellationException("Controlled browser owner retired")
        }
        return withContext(Dispatchers.Main.immediate) {
            if (!admitted() || selectedBook?.identity != identity) return@withContext false
            performWithCurrentSourceSession(captured) {
                detailState = SourceBookState.Content(detail)
                detailFetchedAtEpochMillis = clockEpochMillis()
                navigate()
            }
        }
    }

    internal suspend fun captureForumSource(
        packageInfo: VerifiedHxpPackage, book: BookIdentity.Remote, readAdmission: suspend () -> Unit = {},
        ownerCurrent: () -> Boolean = { true },
    ): InstalledForumReaderSource {
        require(packageInfo.manifest.sourceId.value == book.sourceId && packageInfo.sourcePolicy?.forum != null)
        val captured = captureSourceSessionLease(book.sourceId) ?: throw sessionSupersededException()
        require(captured.active.packageInfo.packageSha256 == packageInfo.packageSha256 &&
            captured.active.packageInfo.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint)
        val client = captured.client.projections ?: throw sourceNotOpenException()
        val retirement = modern.readRetirement
        // Stable private credential partition survives process restoration; session generation is admission-only.
        val credentialPartition = try {
            SourceGatewayFactory.durableOwner(applicationContext, packageInfo)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            throw sessionSupersededException()
        }
        val authority = modern.normalizedAuthority(captured.active)
        withContext(Dispatchers.IO) {
            val legacyCredential = try {
                SourceGatewayFactory.legacyMediaCredentialRevision(applicationContext, packageInfo)
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                throw sessionSupersededException()
            }
            normalizedStore.migrateForumOwner(book.sourceId, credentialPartition,
                legacyPackage = packageInfo.packageSha256, legacyGrant = packageInfo.effectiveGrantFingerprint,
                legacyCredential = legacyCredential)
        }
        val current = {
            ownerCurrent() && modern.readRetirement == retirement && selectedBook?.identity == book &&
                hasCurrentSourceSessionMemory(captured) &&
                runCatching { modern.normalizedAuthority(captured.active) == authority }.getOrDefault(false)
        }
        var source: InstalledForumReaderSource? = null
        val initialKey = ForumCacheCodec.initialKey(book, SourceSearchStore.digest("${book.sourceId}\u0000$credentialPartition"))
        val admitSource: suspend () -> Unit = {
            withContext(Dispatchers.Main.immediate) {
                if (!current() || source?.isCurrent() == false) throw CancellationException("Forum route retired")
            }
        }
        val readLease = modern.sourceReadLease(packageInfo, requireSourceEnabledAtCapture = false, additionalAdmission = admitSource)
        return InstalledForumReaderSource(packageInfo, book, client, readLease, credentialPartition,
            current = current, atomicCommit = { action ->
                SourceGatewayFactory.withSourceCredentialPublication(applicationContext) {
                    performWithCurrentSourceSession(captured, action)
                }
            },
            captureReadAuthority = {
                val network = captureSourceNetworkLease(book.sourceId) ?: throw sessionSupersededException()
                val native = modern.sourceReadLease(packageInfo, requireSourceEnabledAtCapture = false) {
                    admitSourceRead(network)
                    readAdmission()
                    admitSource()
                }
                ForumReadAuthority(native, normalizedStore.forumWriteEpoch(initialKey)) { action ->
                    SourceGatewayFactory.withSourcePublication(applicationContext) {
                        native.admit()
                        library.withSourceEnabledRevision(book.sourceId, requireNotNull(network.sourceEnabledRevision)) {
                            withContext(Dispatchers.Main.immediate) {
                                requireCurrentSourceSessionMemory(network)
                                action()
                            }
                        }
                    }
                }
            })
            .also { source = it }
    }

    internal fun forumStore(source: InstalledForumReaderSource, media: SourceCoverCacheState?, referrerUrl: String,
        readbacks: OfflineMediaReadbacks? = null): NormalizedForumReaderStore =
        NormalizedForumReaderStore(normalizedStore, source, media, referrerUrl, readbacks)

    /** Captured at the real landing, before any publication or Room queue. Selection only owns UI feedback. */
    internal inner class ReaderWrite(val book: SourceBookSummary) {
        private val selection = selectionGeneration
        private val lease = captureSourceSessionLease(book.identity.sourceId)
        private val revision = lease?.client?.credentialStorageRevision
        private val retirement = modern.readRetirement

        fun forSelection(): Boolean = matchesSelection(book, selection)

        // Never hop back to Main from Room. Publication excludes concurrent installation writes;
        // the original client, handover and read retirement remain live transaction predicates.
        fun admit() {
            if (lease == null || modern.readRetirement != retirement || sessionOwner.generation != lease.active.ownerGeneration ||
                lease.client.credentialStorageRevision != revision || !lease.client.hasCurrentHandover) {
                throw CancellationException("Reader write authority retired")
            }
        }

        suspend fun beforeSave() = withContext(Dispatchers.Main.immediate) {
            admit()
            if (!hasCurrentSourceSession(requireNotNull(lease))) throw CancellationException("Reader session retired")
        }
    }

    internal fun captureReaderWrite(identity: BookIdentity): ReaderWrite? =
        selectedBook?.takeIf { it.identity == identity }?.let { ReaderWrite(it) }

    internal suspend fun saveForumObservation(locator: ReaderLocator, firstVisit: Boolean,
        write: ReaderWrite? = captureReaderWrite(locator.document.book),
        beforeSave: suspend () -> Unit = {}, admission: () -> Unit = {}): Boolean {
        if (write == null || write.book.identity != locator.document.book) return false
        val progress = ReadingProgress(write.book.identity, locator)
        val result = SourceGatewayFactory.withSourcePublication(applicationContext) {
            write.beforeSave()
            beforeSave()
            commitMountedProgress(write.book, progress, firstVisit, preserveExact = true) {
                write.admit()
                admission()
            }
        }
        if (result == ProgressWriteResult.APPLIED) withContext(Dispatchers.Main.immediate) {
            if (write.forSelection()) {
                syncSelectedChapter(locator.document.contentId)
                selectedReadingProgress = progress
                progressKnown = true
            }
        }
        return firstVisit || result == ProgressWriteResult.APPLIED || locator.precision == LocatorPrecision.EXACT
    }

    private fun syncSelectedChapter(contentId: String) {
        val directory = (directoryState as? SourceBookState.Content)?.value ?: return
        selectedChapter = directory.chapters.firstOrNull { it.chapterId == contentId }
    }

    private fun sessionSupersededException() = SourceException(
        code = SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
        diagnostic = SourceDiagnostic(
            correlationId = "source-session-superseded",
            stage = "source-session",
            safeCode = "source-session-superseded",
        ),
    )

    private fun performWithCurrentSourceSession(lease: SourceSessionLease, action: () -> Unit): Boolean =
        try {
            sessionOwner.performWithCurrentClient(lease.active, lease.client, action)
        } catch (_: CancellationException) { false }

    private fun sourceNotOpenException() = SourceException(
        code = SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
        diagnostic = SourceDiagnostic("source-not-open", "source-session", "source-not-open"),
    )

    internal var clockEpochMillis: () -> Long = System::currentTimeMillis
    internal var isOnlineCheck: () -> Boolean = { isNetworkOnline(applicationContext) }
    private val coalescerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val requestCoalescer = SourceRequestCoalescer(coalescerScope)
    private val observationWrites = Mutex()
    internal var readerStorageFeedback: ((Int) -> Unit)? = null

    /** Catch outside Room, never inside a transaction or in the owner's recorded-mount guard. */
    internal suspend fun withReaderStorageFeedback(
        committed: Boolean = false,
        consumer: ((Int) -> Unit)? = readerStorageFeedback,
        write: suspend () -> Unit,
    ): Boolean {
        val selection = selectionGeneration
        val source = mediaOwnerGeneration
        val retirement = mediaRetirement
        val failure = try {
            write()
            return true
        } catch (error: android.database.sqlite.SQLiteException) {
            error
        } catch (error: java.io.IOException) {
            error
        }
        currentCoroutineContext().ensureActive()
        withContext(Dispatchers.Main.immediate) {
            if (consumer != null && consumer === readerStorageFeedback && selection == selectionGeneration &&
                source == mediaOwnerGeneration && retirement == mediaRetirement && !applicationContext.reportImportIsolation(failure)) {
                consumer(if (committed) R.string.reader_progress_refresh_failed else R.string.publication_progress_write_failed)
            }
        }
        return false
    }

    /** Both the first settled flush and subsequent displayed positions use the same failure boundary. */
    internal suspend fun commitForumObservation(save: suspend () -> Boolean, notify: suspend () -> Unit) {
        val consumer = readerStorageFeedback
        var saved = false
        applicationContext.withImportMutationFeedback {
            withReaderStorageFeedback(consumer = consumer) { saved = save() }
            if (saved) withReaderStorageFeedback(committed = true, consumer = consumer, write = notify)
        }
    }

    /** Accept on Main now. The source lifetime, not a departing composition, owns the receipt. */
    internal fun submitReaderObservation(write: suspend () -> Unit): Job = coalescerScope.launch(Dispatchers.Main.immediate) {
        applicationContext.withImportMutationFeedback { withReaderStorageFeedback(write = write) }
    }
    internal var detailFetchedAtEpochMillis: Long? = null
        private set
    internal var directoryFetchedAtEpochMillis: Long? = null
        private set

    val remoteLibrary = SourceRemoteLibraryCoordinator(
        context = context,
        library = library,
        sessionOwner = sessionOwner,
        remoteCapabilitySetFingerprint = remoteCapabilitySetFingerprint,
        requestCoalescer = requestCoalescer,
        clockEpochMillis = { clockEpochMillis() },
        isOnlineCheck = { isOnlineCheck() },
    )

    fun isDeviceOnline(): Boolean = isOnlineCheck()

    fun requiresOwnerVerification(sourceId: String): Boolean {
        val pkg = sessionOwner.active()?.packageInfo?.takeIf { it.manifest.sourceId.value == sourceId }
            ?: operationPackage?.takeIf { it.manifest.sourceId.value == sourceId }
            ?: return false
        return SourceGatewayFactory.ownerGeneration(applicationContext, pkg) == null
    }

    suspend fun shouldAutoRefreshLegacyMirror(packageInfo: VerifiedHxpPackage): Boolean {
        val sourceId = packageInfo.manifest.sourceId.value
        val online = isOnlineCheck()
        if (!online) return false
        if (!packageInfo.hasWebsiteFavorites) return false
        val ownerGeneration = SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo) ?: return false
        if (library.sourceRemotePolicy(sourceId)?.favoritesPullEnabled == false) return false
        val durableOwner = try {
            withContext(Dispatchers.IO) { SourceGatewayFactory.durableOwner(applicationContext, packageInfo) }
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            return false
        }
        val snapshot = remoteMirrorSnapshot(packageInfo)
        val updatedAt = library.mirrorSnapshotUpdatedAt(sourceId, durableOwner)
        return evaluateFreshness(
            fetchedAtEpochMillis = updatedAt?.toEpochMilli(),
            nowEpochMillis = clockEpochMillis(),
            thresholdMillis = FOLDER_FRESHNESS_MILLIS,
            isOnline = online,
            manualRefresh = false,
            requiresVerificationOrUid = ownerGeneration == null,
            isCompleteSnapshot = snapshot?.membershipComplete == true,
        ) == FreshnessDecision.STALE_FETCH
    }
    private fun cancelPendingChapterWrites(sourceId: String) {
        pendingChapterWrites.entries.removeAll { (key, pending) ->
            if (key.first.sourceId == sourceId) {
                pending.cancel()
                true
            } else false
        }
    }

    private fun persistInteractiveDocument(
        active: SourceSessionLease,
        book: SourceBookSummary,
        chapter: SourceChapter,
        document: ReaderDocument,
        authority: String?,
        fence: NormalizedSourceStore.ExpectedExplicitWriteEpoch,
    ) {
        // A late consume must not cancel a newer pending write. The store checks again under lock.
        if (closing || !normalizedStore.isCurrent(fence)) return
        val key = book.identity to chapter.chapterId
        pendingChapterWrites.remove(key)?.cancel()
        val writeJob = persistenceScope.launch(
            context = fence,
            start = kotlinx.coroutines.CoroutineStart.LAZY,
        ) {
            try {
                writeNormalized(active) { commit ->
                    normalizedStore.writeDocument(
                        book.identity,
                        document,
                        authority,
                        NormalizedSourceStore.ChapterAcquisition(active.active.packageInfo.packageSha256, chapter),
                        commit,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SourceException) {
                // Source disabled or session retired during background persistence; skip cleanly.
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                // Credential partition retired during background persistence; skip cleanly.
            } catch (_: StorageException) {
                // Local storage quota/IO failure during opportunistic persistence; skip cleanly.
            } catch (_: java.io.IOException) {
                // Local IO failure during opportunistic persistence; skip cleanly.
            } catch (_: android.database.sqlite.SQLiteException) {
                // Database availability/migration error during background persistence; skip cleanly.
            }
        }
        pendingChapterWrites[key] = writeJob
        normalizedStore.registerInFlightWrite(
            fence.storageKey,
            writeJob,
            bookStorageKey = book.identity.storageKey,
        )
        writeJob.invokeOnCompletion { pendingChapterWrites.remove(key, writeJob) }
        writeJob.start()
    }

    internal suspend fun sourceOptionsChanged(sourceId: String, sourceEnabledChanged: Boolean, favoritesPullChanged: Boolean) {
        if (sourceEnabledChanged) {
            sessionOwner.discardInactive(sourceId)
            if (homeCachePartition?.sourceId == sourceId) home.invalidateSession()
            requestCoalescer.cancelOwner(sourceId)
            val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(sourceId) }
            if (policy?.sourceEnabled == false) {
                cancelPendingChapterWrites(sourceId)
                org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(sourceId)
            }
        }
        modern.sourceOptionsChanged(sourceId, sourceEnabledChanged, favoritesPullChanged)
        if (sourceEnabledChanged) seededDetailNavigation = null
        // Keep session, native tokens, local projections and durable cache partitions intact.
        // Captured ordinary reads and search/update leases independently fence their own revisions.
    }

    val home: SourceHomeController = SourceHomeController(
        retryVisibleCovers = coverPresenter::retryFailedVisible,
        canReplayMediaPurpose = {
            val partition = homeCachePartition
            partition != null && captureSourceSessionLease(partition.sourceId)?.active?.packageInfo?.packageSha256 == partition.packageRevision
        },
        replayMediaPurpose = { filters, current ->
            loadHome(filters, useNormalizedCache = false, useTransportCache = true, current = current)
        },
    )
    val modern: ModernSourceController = ModernSourceController(context, library, sessionOwner, normalizedStore,
        retryVisibleCovers = coverPresenter::retryFailedVisible) { existing, summary, at ->
        mergeLibraryBook(existing, summary, at)
    }
    private var pendingFavoriteAction: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease? = null

    fun rememberFavoriteAction(lease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease?) {
        pendingFavoriteAction = lease
    }

    fun takeFavoriteAction(book: BookIdentity.Remote, present: Boolean): org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease? {
        val lease = pendingFavoriteAction
        pendingFavoriteAction = null
        return lease?.takeIf { it.sourceId == book.sourceId && it.bookId == book.remoteBookId && it.desiredPresent == present }
    }
    var detailState: SourceBookState<SourceBookDetail> by mutableStateOf(SourceBookState.Loading)
        private set
    var directoryState: SourceBookState<SourceDirectory> by mutableStateOf(SourceBookState.Loading)
        private set
    private var detailContentOwner: (() -> Boolean)? = null
    private var directoryContentOwner: (() -> Boolean)? = null
    val homeState: SourceHomeViewState
        get() = home.state

    fun configureCoverRepository(state: SourceCoverCacheState) {
        readerMedia = state
        coverPresenter.configure(
            repository = state.repository,
            sourceId = state.sourceId,
            packageRevision = state.packageRevision,
            credentialRevision = state.credentialRevision,
        )
    }

    private fun readerSourceOwner(book: BookIdentity.Remote, lease: SourceSessionLease?): () -> Boolean {
        val ownerGeneration = sessionOwner.generation
        val retirement = modern.readRetirement
        return {
            runCatching {
                selectedBook?.identity == book && sessionOwner.generation == ownerGeneration && modern.readRetirement == retirement &&
                    (lease == null || sessionOwner.clientForDisplayOnly(lease.active.packageInfo, lease.active.ownerGeneration) === lease.client)
            }.getOrDefault(false)
        }
    }

    /** Preserve source/credential ownership; only online leases also require their enabled revision. */
    private fun readerPublication(lease: SourceSessionLease): suspend (() -> Unit) -> Unit = { action ->
        SourceGatewayFactory.withSourcePublication(applicationContext) {
            if (!hasCurrentSourceSession(lease)) throw CancellationException("Reader publication owner retired")
            val publish = {
                SourceGatewayFactory.withSourceCredentialPublication(applicationContext) {
                    if (!hasCurrentSourceSession(lease) || !performWithCurrentSourceSession(lease, action))
                        throw CancellationException("Reader publication owner retired")
                }
            }
            val revision = lease.sourceEnabledRevision
            if (revision == null) withContext(Dispatchers.Main.immediate) { publish() }
            else library.withSourceEnabledRevision(lease.active.packageInfo.manifest.sourceId.value, revision) {
                withContext(Dispatchers.Main.immediate) { publish() }
            }
        }
    }

    /** Reader media retains the exact source/credential owner, never a replacement live session. */
    private fun readerImageOwner(
        book: BookIdentity.Remote,
        lease: SourceSessionLease?,
        sourceOwner: () -> Boolean,
    ): (CoverRepository, String, String) -> Boolean {
        val credentialPartition = lease?.takeIf { it.active.packageInfo.sourcePolicy != null }?.let {
            try {
                SourceGatewayFactory.durableOwner(applicationContext, it.active.packageInfo)
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                null
            }
        }
        return { repository, packageRevision, credentialRevision ->
            val media = readerMedia
            lease != null && sourceOwner() &&
                (lease.active.packageInfo.sourcePolicy == null ||
                    (media != null && media.repository === repository &&
                        media.sourceId == book.sourceId && media.packageRevision == packageRevision &&
                        packageRevision == lease.active.packageInfo.packageSha256 && media.credentialRevision == credentialRevision &&
                        credentialRevision == credentialPartition))
        }
    }

    fun setCoverVisible(book: SourceBookSummary, visible: Boolean) {
        coverPresenter.setVisible(book, visible)
    }

    fun retryFailedVisibleCovers() = coverPresenter.retryFailedVisible()

    fun coverState(book: SourceBookSummary): org.tsuyomi.core.media.api.CoverUiState =
        coverPresenter.state(book)

    var selectedBook: SourceBookSummary? by mutableStateOf(null)
        private set
    private var readingHandoverGeneration: String? = null
    internal var selectionPending by mutableStateOf(false)
        private set
    internal var progressKnown by mutableStateOf(false)
        private set
    internal var completedChaptersKnown by mutableStateOf(false)
        private set
    internal var navigationSaveFailed by mutableStateOf(false)
        private set
    private var snapshotPending = false
    internal val navigationSession = java.util.UUID.randomUUID().toString()
    internal var readerSelectionId: String? = null
        private set
    @Volatile private var latestSnapshot: SourceFlowSnapshot? = null
    var selectedChapter: SourceChapter? by mutableStateOf(null)
        private set
    var completedChapterIds: Set<String> by mutableStateOf(emptySet())
        private set
    var selectedReadingProgress: ReadingProgress? by mutableStateOf(null)
        private set
    private var verifiedChapterLoad: SourceReaderLoad? = null
    internal class ReaderPresentation(
        val packageInfo: VerifiedHxpPackage,
        val bookmarks: List<ReaderLocator>,
        val requestedFlow: org.tsuyomi.core.preferences.RequestedReaderFlow,
    )

    internal class PreparedResume(
        val load: SourceReaderLoad,
        val presentation: ReaderPresentation? = null,
        val cacheChecked: Boolean = false,
        var inFlightChapter: kotlinx.coroutines.Deferred<SourceReaderLoad>? = null,
    )

    private class PendingResume(
        val resume: PreparedResume,
        val token: String? = null,
        val admits: ((SavedStateHandle) -> Boolean)? = null,
    )
    private var preparedResumeLoad: PendingResume? = null
    private class SeededDetailNavigation(
        val identity: BookIdentity.Remote,
        val selectionGeneration: Long,
        val directoryGeneration: Long,
        val authority: String?,
        val retirement: Long,
        val offlineOnly: Boolean,
        val onlinePackageSha256: String?,
        val cachedDetail: NormalizedSourceStore.DetailForRestore?,
        val timedDirectory: TimedSourceCacheEntry<SourceDirectory>?,
    )
    private var seededDetailNavigation: SeededDetailNavigation? = null
    private class VerifiedChapterStage(
        val book: SourceBookSummary,
        val selection: Long,
        val retirement: Long,
        val lease: SourceSessionLease,
        val document: ReaderDocument,
        val restoredLocator: ReaderLocator?,
        val operationCurrent: () -> Boolean,
    )
    private var verifiedChapterStage: VerifiedChapterStage? = null
    private var verifiedChapterRequest = 0L

    @Volatile internal var selectionGeneration = 0L
        private set
    private val directoryReadGeneration = AtomicLong(0L)
    internal fun favoriteSelectionOwner(book: SourceBookSummary): () -> Boolean {
        val generation = selectionGeneration
        return { matchesSelection(book, generation) }
    }
    private val sourceOpenRequestLock = Any()
    private var sourceOpenRequestGeneration = 0L
    private var sourceOpenRequestPackageSha256: String? = null

    private fun beginSourceOpenRequest(packageInfo: VerifiedHxpPackage): Long = synchronized(sourceOpenRequestLock) {
        if (sourceOpenRequestPackageSha256 != packageInfo.packageSha256) {
            sourceOpenRequestPackageSha256 = packageInfo.packageSha256
            sourceOpenRequestGeneration++
        }
        sourceOpenRequestGeneration
    }

    private fun isCurrentSourceOpenRequest(generation: Long): Boolean =
        synchronized(sourceOpenRequestLock) { sourceOpenRequestGeneration == generation }

    internal fun chapterVerifiedPageSelectionOwner(): () -> Boolean {
        val book = selectedBook
        val generation = selectionGeneration
        return { book != null && matchesSelection(book, generation) }
    }

    suspend fun chapterVerifiedPageRequestUrl(targetChapter: SourceChapter? = selectedChapter): String? {
        val book = selectedBook ?: return null
        val chapter = targetChapter?.takeIf { it.url.isNotBlank() } ?: return null
        val generation = selectionGeneration
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return null
        return sourceOrNull {
            admitSourceRead(lease)
            lease.client.chapterRequestUrl(chapter, book.identity.remoteBookId).also { admitSourceRead(lease) }
        }
            ?.takeIf { matchesSelection(book, generation) && hasCurrentSourceSession(lease) }
    }

    suspend fun chapterVerifiedPage(
        snapshot: CapturedVerifiedPage,
        targetChapter: SourceChapter? = selectedChapter,
        operationCurrent: () -> Boolean = { true },
    ): Boolean {
        val request = ++verifiedChapterRequest
        verifiedChapterStage = null
        verifiedChapterLoad = null
        val book = selectedBook ?: return false
        val chapter = targetChapter?.takeIf { it.url.isNotBlank() } ?: return false
        val generation = selectionGeneration
        val retirement = modern.readRetirement
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return false
        // This bridge belongs only to the explicitly accepted legacy verified-page operation.
        if (lease.active.packageInfo.sourcePolicy != null) return false
        fun currentChapter() = request == verifiedChapterRequest && operationCurrent() &&
            matchesSelection(book, generation) && modern.readRetirement == retirement && hasCurrentSourceSession(lease)
        val restored = library.progress(book.identity)?.locator
            ?.takeIf { it.document.contentId == chapter.chapterId }
        if (!currentChapter()) return false
        return try {
            admitSourceRead(lease)
            val document = lease.client.chapterVerifiedPage(chapter, book.identity.remoteBookId, snapshot, admission = { admitSourceRead(lease) })
            admitSourceRead(lease)
            if (!currentChapter()) return false
            if (document.identity.book != book.identity || document.identity.contentId != chapter.chapterId) throw wrongChapterIdentity()
            // No Reader load or normalized publication exists until browser finish and exact reopen.
            performWithCurrentSourceSession(lease) {
                verifiedChapterStage = VerifiedChapterStage(book, generation, retirement, lease, document, restored, operationCurrent)
            }
        } catch (error: SourceException) {
            if (!currentChapter()) return false
            val sourceOwner = readerSourceOwner(book.identity, lease)
            performWithCurrentSourceSession(lease) {
                verifiedChapterLoad = SourceReaderLoad(sourceOwner = sourceOwner,
                    imageOwner = readerImageOwner(book.identity, lease, sourceOwner), failure = error, restoredLocator = restored)
            }
            false
        }
    }

    /** Only the successful browser-finish callback may settle this exact parsed operation. */
    suspend fun completeChapterVerifiedPage(): Boolean {
        val staged = verifiedChapterStage ?: return false
        fun pending() = verifiedChapterStage === staged && staged.operationCurrent() &&
            matchesSelection(staged.book, staged.selection) && modern.readRetirement == staged.retirement
        try {
            currentCoroutineContext().ensureActive()
            if (!pending() || !hasCurrentSourceSessionMemory(staged.lease)) return false
            val sourceId = staged.book.identity.sourceId
            val policy = library.sourceRemotePolicy(sourceId)
            if (!pending() || policy?.sourceEnabled == false ||
                (policy?.sourceEnabledRevision ?: 0L) != staged.lease.sourceEnabledRevision) return false
            if (!reopenAfterVerifiedPage(false, staged.lease.active) || !pending()) return false
            val lease = captureSourceNetworkLease(sourceId) ?: return false
            val original = staged.lease.active
            if (lease.active.ownerGeneration != original.ownerGeneration + 1 ||
                lease.active.packageInfo.packageSha256 != original.packageInfo.packageSha256 ||
                lease.active.packageInfo.effectiveGrantFingerprint != original.packageInfo.effectiveGrantFingerprint ||
                lease.sourceEnabledRevision != staged.lease.sourceEnabledRevision) return false
            admitSourceRead(lease)
            if (!pending()) return false
            val authority = normalizedAuthority(sourceId)
            val directoryRevision = directoryReadGeneration.get()
            // Renewal retires the live directory owner. Re-admit the retained directory under
            // the renewed authority without another native chapter or directory request.
            val retainedTimedDirectory = if (readerDirectory(staged.book.identity) == null) withContext(Dispatchers.IO) {
                normalizedStore.readTimedDirectory(staged.book.identity, authority)?.takeIf { entry ->
                    entry.value.bookIdentity == staged.book.identity &&
                        entry.value.chapters.any { it.chapterId == staged.document.identity.contentId }
                }
            } else null
            writeNormalized(lease) { commit ->
                normalizedStore.writeDocument(staged.book.identity, staged.document, authority) { replace ->
                    commit {
                        if (!pending()) throw CancellationException("Verified chapter settlement retired")
                        replace()
                    }
                }
            }
            admitSourceRead(lease)
            if (!pending()) return false
            val sourceOwner = readerSourceOwner(staged.book.identity, lease)
            val publish = readerPublication(lease)
            publish {
                if (!pending()) throw CancellationException("Verified chapter settlement retired")
                if (retainedTimedDirectory != null && directoryReadGeneration.get() == directoryRevision &&
                    readerDirectory(staged.book.identity) == null && normalizedAuthority(sourceId) == authority) {
                    directoryState = SourceBookState.Content(retainedTimedDirectory.value)
                    directoryFetchedAtEpochMillis = retainedTimedDirectory.fetchedAtEpochMillis
                    directoryContentOwner = controlledBrowserOwner(lease.active.packageInfo)
                }
                verifiedChapterLoad = SourceReaderLoad(sourceOwner = sourceOwner,
                    imageOwner = readerImageOwner(staged.book.identity, lease, sourceOwner),
                    document = staged.document, restoredLocator = staged.restoredLocator, publication = publish)
            }
            return true
        } catch (_: SourceException) {
            currentCoroutineContext().ensureActive()
            return false
        } catch (_: CancellationException) {
            // Authority retirement is a rejected completion, not cancellation of this browser job.
            currentCoroutineContext().ensureActive()
            return false
        } finally {
            if (verifiedChapterStage === staged) verifiedChapterStage = null
        }
    }

    fun discardChapterVerifiedPage() {
        verifiedChapterRequest++
        verifiedChapterStage = null
        verifiedChapterLoad = null
    }

    fun chapterVerifiedPageDiagnostic(): SourceDiagnostic? = verifiedChapterLoad?.failure?.diagnostic

    fun consumeVerifiedChapterLoad(): SourceReaderLoad? =
        verifiedChapterLoad.also { verifiedChapterLoad = null }

    fun consumePreparedResumeLoad(): SourceReaderLoad? {
        val pending = preparedResumeLoad?.takeIf { it.token == null } ?: return null
        preparedResumeLoad = null
        pending.resume.inFlightChapter?.cancel()
        return pending.resume.load
    }

    internal fun consumePreparedResumeLoad(savedState: SavedStateHandle): PreparedResume? {
        val token = savedState.remove<String>(ReaderPreparedResumeKey) ?: return null
        val pending = preparedResumeLoad?.takeIf { it.token == token } ?: return null
        preparedResumeLoad = null
        val admitted = pending.admits?.invoke(savedState) == true
        if (!admitted) {
            pending.resume.inFlightChapter?.cancel()
            return null
        }
        return pending.resume
    }

    internal fun stagePreparedResumeLoad(
        resume: PreparedResume, pkg: VerifiedHxpPackage, book: SourceBookSummary, chapter: SourceChapter,
        arguments: android.os.Bundle, entryCurrent: (SavedStateHandle) -> Boolean,
    ): String {
        val token = java.util.UUID.randomUUID().toString()
        val selection = readerSelectionId
        val generation = selectionGeneration
        val session = controlledBrowserOwner(pkg)
        val handover = arguments.getString(ReaderHandoverGenerationKey)
        val summary = arguments.getString(ReaderSummaryKey)
        // The navigation Bundle and SavedStateHandle can share the mutable chapter bytes.
        val encoded = requireNotNull(arguments.getByteArray(ReaderChapterKey)).copyOf()
        val load = resume.load
        clearPreparedResumeLoad()
        preparedResumeLoad = PendingResume(resume, token) { state ->
            entryCurrent(state) && (resume.presentation == null || (resume.presentation.packageInfo === pkg &&
                !load.offlineOnly && load.failure == null)) &&
                generation == selectionGeneration && selection != null && selection == readerSelectionId &&
                selection == state.get<String>(ReaderSelectionIdKey) && navigationSession == state.get<String>(ReaderNavigationSessionKey) &&
                selectedBook == book && selectedChapter == chapter && summary == state.get<String>(ReaderSummaryKey) &&
                encoded.contentEquals(state.get<ByteArray>(ReaderChapterKey)) && state.get<String>(ReaderFragmentKey) == null &&
                state.get<String>(ReaderLandedIdKey) == null && state.get<String>(NativeReadSessionOnlyKey) == null &&
                (state.get<Long>(NativeReadRenewalRetryKey) ?: 0L) == 0L && (state.get<Long>(VerifiedChapterResultSequenceKey) ?: 0L) == 0L &&
                load.offlineOnly == state.get<Boolean>(ReaderOfflineKey) && book.identity.sourceId == state.get<String>(ReaderSourceIdKey) &&
                pkg.packageSha256 == state.get<String>(ReaderPackageShaKey) &&
                pkg.effectiveGrantFingerprint.orEmpty() == state.get<String>(ReaderGrantKey) &&
                handover == state.get<String>(ReaderHandoverGenerationKey) &&
                load.document?.identity?.let { it.book == book.identity && it.contentId == chapter.chapterId } != false &&
                load.restoredLocator?.document?.let { it.book == book.identity && it.contentId == chapter.chapterId } != false &&
                sessionOwner.active()?.packageInfo === pkg && session() && load.sourceOwner() &&
                SourceGatewayFactory.admitsSavedNavigation(applicationContext, pkg, handover)
        }
        return token
    }

    internal fun discardPreparedResumeLoad(token: String) {
        if (preparedResumeLoad?.token == token) clearPreparedResumeLoad()
    }

    private fun clearPreparedResumeLoad() {
        preparedResumeLoad?.resume?.inFlightChapter?.cancel()
        preparedResumeLoad = null
    }

    internal fun startPreparedChapter(
        book: SourceBookSummary,
        chapter: SourceChapter,
        cacheChecked: Boolean = true,
    ): kotlinx.coroutines.Deferred<SourceReaderLoad> {
        val generation = selectionGeneration
        return coalescerScope.async(Dispatchers.Main.immediate) {
            if (!matchesSelection(book, generation)) throw CancellationException("Prepared resume retired")
            requestChapter(
                book = book,
                chapter = chapter,
                offlineOnly = false,
                prefetchedLoad = null,
                refresh = false,
                restoreProgress = true,
                cacheChecked = cacheChecked,
                deferPersistToPublish = true,
            )
        }
    }


    suspend fun open(packageInfo: VerifiedHxpPackage): SourceSessionOpenResult =
        open(packageInfo, beginSourceOpenRequest(packageInfo))

    private suspend fun open(
        packageInfo: VerifiedHxpPackage,
        requestGeneration: Long,
    ): SourceSessionOpenResult {
        if (!isCurrentSourceOpenRequest(requestGeneration)) return SourceSessionOpenResult.SUPERSEDED
        if (!SourceGatewayFactory.canUseOwner(applicationContext, packageInfo)) return SourceSessionOpenResult.UNAVAILABLE
        val result = sessionOwner.open(packageInfo, onPackageChanged = {
            cancelPendingChapterWrites(packageInfo.manifest.sourceId.value)
            requestCoalescer.cancelOwner(packageInfo.manifest.sourceId.value)
            modern.retire()
            resetReadingState()
            remoteLibrary.reset()
        })
        if (!isCurrentSourceOpenRequest(requestGeneration)) return SourceSessionOpenResult.SUPERSEDED
        when (result) {
            SourceSessionOpenResult.ALREADY_OPEN -> {
                if (!sessionOwner.performWhenReady(packageInfo) { commitHomeSource(packageInfo) }) {
                    return SourceSessionOpenResult.SUPERSEDED
                }
            }
            SourceSessionOpenResult.OPENED, SourceSessionOpenResult.PACKAGE_CHANGED -> {
                if (!sessionOwner.performWhenReady(packageInfo) {
                        commitHomeSource(packageInfo)
                    }
                ) return SourceSessionOpenResult.SUPERSEDED
            }
            SourceSessionOpenResult.UNAVAILABLE -> {
                sessionOwner.performForLatestRequest(packageInfo) { sourceBecameUnavailable() }
            }
            SourceSessionOpenResult.SUPERSEDED -> Unit
        }
        return result
    }

    internal fun prewarmActiveRuntime(sourceId: String) {
        captureSourceSessionLease(sourceId)?.client?.prewarmRuntime(coalescerScope)
    }

    internal data class HomeSeedRead(
        val mediaRevision: String,
        val durableOwner: String,
        val cachedPage: SourceHomePage?,
        val missingMediaPurpose: Boolean,
    )

    private suspend fun readHomeSeed(
        packageInfo: VerifiedHxpPackage,
        readCachedPage: Boolean,
    ): HomeSeedRead = withContext(Dispatchers.IO) {
        val sourceId = packageInfo.manifest.sourceId.value
        val owner = SourceGatewayFactory.durableOwner(applicationContext, packageInfo)
        val revision = SourceGatewayFactory.mediaCredentialRevision(applicationContext, packageInfo)
        normalizedStore.bindHomeOwner(sourceId, packageInfo.packageSha256, revision, owner)
        var missingMediaPurpose = false
        val cachedPage = if (readCachedPage) {
            normalizedStore.readHome(
                sourceId = sourceId,
                packageRevision = packageInfo.packageSha256,
                credentialRevision = revision,
                selectedFilters = emptyMap(),
                cursor = null,
                onMissingMediaPurpose = { missingMediaPurpose = true },
            )
        } else null
        HomeSeedRead(revision, owner, cachedPage, missingMediaPurpose)
    }

    internal suspend fun readHomeSeedForNavigation(packageInfo: VerifiedHxpPackage): Pair<String, HomeSeedRead>? {
        if (packageInfo.sourcePolicy?.home != null || !packageInfo.hasSourceHome) return null
        if (operationPackage?.packageSha256 == packageInfo.packageSha256 && home.state !is SourceHomeViewState.Idle) return null
        val handover = SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo) ?: return null
        val seed = try {
            readHomeSeed(packageInfo, readCachedPage = true)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            return null
        } catch (_: StorageException) {
            return null
        } catch (_: java.io.IOException) {
            return null
        }
        return handover to seed
    }

    internal fun applyHomeSeedForNavigation(packageInfo: VerifiedHxpPackage, preRead: Pair<String, HomeSeedRead>) {
        if (home.state !is SourceHomeViewState.Idle) return
        val (handover, seed) = preRead
        if (SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo) != handover) return
        val currentOwner = try {
            SourceGatewayFactory.durableOwner(applicationContext, packageInfo)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            return
        }
        val currentMediaRev = try {
            SourceGatewayFactory.mediaCredentialRevision(applicationContext, packageInfo)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            return
        }
        if (currentOwner != seed.durableOwner || currentMediaRev != seed.mediaRevision) return
        if (operationPackage?.packageSha256 != packageInfo.packageSha256 ||
            operationPackage?.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) return
        val partition = HomeCachePartition(
            sourceId = packageInfo.manifest.sourceId.value,
            packageRevision = packageInfo.packageSha256,
            credentialRevision = seed.mediaRevision,
            packageInfo = packageInfo,
            handoverGeneration = handover,
        )
        homeCachePartition = partition
        commitHomeSource(packageInfo)
        seed.cachedPage?.let { page ->
            if (seed.missingMediaPurpose) home.markCachedMediaPurposeMissing(page, requestedFilters = emptyMap())
            home.acceptVerifiedPage(page)
        }
    }

    internal suspend fun seedCachedHomeForNavigation(packageInfo: VerifiedHxpPackage) {
        val preRead = readHomeSeedForNavigation(packageInfo) ?: return
        applyHomeSeedForNavigation(packageInfo, preRead)
    }

    suspend fun openHome(packageInfo: VerifiedHxpPackage): SourceSessionOpenResult {
        val requestGeneration = beginSourceOpenRequest(packageInfo)
        val sourceId = packageInfo.manifest.sourceId.value
        val handover = SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo) ?: return SourceSessionOpenResult.UNAVAILABLE
        fun custodyCurrent() = SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo) == handover
        val existingPartition = homeCachePartition?.takeIf {
            it.sourceId == sourceId && it.packageRevision == packageInfo.packageSha256 && it.handoverGeneration == handover
        }
        val seed: HomeSeedRead?
        val partition = if (existingPartition != null && home.state is SourceHomeViewState.Content) {
            seed = null
            existingPartition
        } else {
            try {
                val read = readHomeSeed(packageInfo, readCachedPage = home.state is SourceHomeViewState.Idle || existingPartition == null)
                seed = read
                HomeCachePartition(
                    sourceId = sourceId,
                    packageRevision = packageInfo.packageSha256,
                    credentialRevision = read.mediaRevision,
                    packageInfo = packageInfo,
                    handoverGeneration = handover,
                )
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                return SourceSessionOpenResult.UNAVAILABLE
            }
        }
        if (!isCurrentSourceOpenRequest(requestGeneration)) return SourceSessionOpenResult.SUPERSEDED
        if (!custodyCurrent()) return SourceSessionOpenResult.UNAVAILABLE
        if (homeCachePartition != partition) {
            home.invalidateSession()
            homeCachePartition = partition
        }
        commitHomeSource(packageInfo)
        if (home.state is SourceHomeViewState.Idle) {
            var missingMediaPurpose = seed?.missingMediaPurpose == true
            val cachedPage = if (seed != null) seed.cachedPage else withContext(Dispatchers.IO) {
                normalizedStore.readHome(
                    sourceId = partition.sourceId,
                    packageRevision = partition.packageRevision,
                    credentialRevision = partition.credentialRevision,
                    selectedFilters = emptyMap(),
                    cursor = null,
                    onMissingMediaPurpose = { missingMediaPurpose = true },
                )
            }
            if (!isCurrentSourceOpenRequest(requestGeneration)) return SourceSessionOpenResult.SUPERSEDED
            if (!custodyCurrent()) return SourceSessionOpenResult.UNAVAILABLE
            cachedPage?.let { page ->
                if (missingMediaPurpose) home.markCachedMediaPurposeMissing(page, requestedFilters = emptyMap())
                home.acceptVerifiedPage(page)
            }
        }
        val result = open(packageInfo, requestGeneration)
        if (result == SourceSessionOpenResult.OPENED ||
            result == SourceSessionOpenResult.PACKAGE_CHANGED ||
            (result == SourceSessionOpenResult.ALREADY_OPEN && home.activePageMissingMediaPurpose)
        ) {
            val activeCredentialRevision = try {
                withContext(Dispatchers.IO) {
                    SourceGatewayFactory.mediaCredentialRevision(applicationContext, packageInfo)
                }
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                return SourceSessionOpenResult.UNAVAILABLE
            }
            if (!isCurrentSourceOpenRequest(requestGeneration)) return SourceSessionOpenResult.SUPERSEDED
            sessionOwner.performWhenReady(packageInfo) {
                if (activeCredentialRevision != partition.credentialRevision) {
                    home.invalidateSession()
                    homeCachePartition = partition.copy(credentialRevision = activeCredentialRevision)
                }
                if (home.activePageMissingMediaPurpose || activeCredentialRevision != partition.credentialRevision) {
                    home.replayMissingMediaPurpose()
                }
            }
        }
        return result
    }

    fun commitHomeSource(packageInfo: VerifiedHxpPackage) {
        val sourceId = packageInfo.manifest.sourceId.value
        if (homeCachePartition?.let { partition ->
                partition.sourceId != sourceId || partition.packageRevision != packageInfo.packageSha256
            } == true
        ) {
            homeCachePartition = null
        }
        home.bindSource(sourceId, packageInfo.packageSha256)
    }

    internal var homePresentationEpoch by mutableStateOf(0L)
        private set

    internal fun trimParkedHomes() {
        homePresentationEpoch++
        sessionOwner.trimParkedHomes()
    }
    internal fun discardInactiveSource(sourceId: String) = sessionOwner.discardInactive(sourceId)

    private fun sessionCurrent(packageInfo: VerifiedHxpPackage, client: SourceFlowSession, partition: HomeCachePartition?): Boolean {
        if (!SourceGatewayFactory.canUseOwner(applicationContext, packageInfo)) return false
        return try {
            (client.credentialStorageRevision == null ||
                client.credentialStorageRevision == SourceGatewayFactory.credentialStorageRevision(applicationContext, packageInfo)) &&
                (packageInfo.sourcePolicy == null || client.projections == null ||
                    client.credentialAuthority == SourceGatewayFactory.searchCredentialAuthority(applicationContext, packageInfo)) &&
                (partition == null || partition.handoverGeneration == SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo) &&
                    partition.credentialRevision == SourceGatewayFactory.mediaCredentialRevision(applicationContext, packageInfo))
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            false
        }
    }

    suspend fun prepareSourceSession(packageInfo: VerifiedHxpPackage): PreparedSourceSession? {
        if (!SourceGatewayFactory.canUseOwner(applicationContext, packageInfo)) return null
        return sessionOwner.prepare(packageInfo) { parked ->
            withContext(Dispatchers.IO) {
                val id = packageInfo.manifest.sourceId.value
                val evidence = parked.home.modern?.evidence
                val policy = library.sourceRemotePolicy(id)
                val availability = library.sourceAvailability(id)
                policy?.sourceEnabled != false && availability?.available == true &&
                    (evidence == null || evidence.availability == availability &&
                        evidence.sourceEnabledRevision == (policy?.sourceEnabledRevision ?: 0L)) &&
                    sessionCurrent(packageInfo, parked.client, parked.home.partition)
            }
        }
    }

    private fun departingHome(previous: ActiveSourceSession): ParkedSourceHome? {
        if (previous.packageInfo.sourcePolicy?.home != null) {
            return modern.parkHome()?.let { ParkedSourceHome(modern = it) }
        }
        val partition = homeCachePartition?.takeIf { it.packageRevision == previous.packageInfo.packageSha256 } ?: return null
        val saved = home.parkHome()?.takeIf { it.sourceId == partition.sourceId } ?: return null
        return ParkedSourceHome(legacy = saved, partition = partition)
    }

    fun commitPreparedSourceSession(prepared: PreparedSourceSession): Boolean {
        val packageInfo = prepared.packageInfo
        val saved = prepared.borrowed?.home
        if (!sessionCurrent(packageInfo, prepared.client, saved?.partition)) return false
        val previous = sessionOwner.active()
        if (!sessionOwner.commitPrepared(prepared, previous?.let(::departingHome))) return false
        synchronized(sourceOpenRequestLock) {
            sourceOpenRequestPackageSha256 = packageInfo.packageSha256
            sourceOpenRequestGeneration++
        }
        previous?.let { requestCoalescer.cancelOwner(it.packageInfo.manifest.sourceId.value) }
        modern.retire()
        resetReadingState()
        remoteLibrary.reset()
        commitHomeSource(packageInfo)
        homeCachePartition = saved?.partition
        saved?.legacy?.let(home::restoreHome)
        saved?.modern?.let(modern::restoreHome)
        return true
    }

    fun discardPreparedSourceSession(prepared: PreparedSourceSession) {
        sessionOwner.discardPrepared(prepared)
    }
    suspend fun pullRemoteLibrary(packageInfo: VerifiedHxpPackage): RemoteLibraryPullResult =
        when (open(packageInfo)) {
            SourceSessionOpenResult.UNAVAILABLE -> RemoteLibraryPullResult.Failure("source-unavailable")
            SourceSessionOpenResult.SUPERSEDED -> RemoteLibraryPullResult.Failure("source-changed")
            else -> remoteLibrary.pull(packageInfo)
        }

    internal suspend fun pullRemoteLibrary(
        packageInfo: VerifiedHxpPackage,
        aggregateLimitBytes: Long,
    ): RemoteLibraryPullResult = when (open(packageInfo)) {
        SourceSessionOpenResult.UNAVAILABLE -> RemoteLibraryPullResult.Failure("source-unavailable")
        SourceSessionOpenResult.SUPERSEDED -> RemoteLibraryPullResult.Failure("source-changed")
        else -> remoteLibrary.pull(packageInfo, aggregateLimitBytes)
    }

    suspend fun copyRemoteLibraryToLocal(packageInfo: VerifiedHxpPackage, books: Collection<SourceBookSummary>, expectedOwner: (() -> Boolean)? = null): RemoteLibraryCopyResult? {
        val sourceId = packageInfo.manifest.sourceId.value
        if (books.any { it.identity.sourceId != sourceId }) return null
        if (expectedOwner?.invoke() == false) return null
        val selected = books.mapTo(linkedSetOf()) { it.identity }
        if (packageInfo.sourcePolicy == null) return remoteLibrary.copyToLocal(packageInfo, selected, expectedOwner)
        val retainedOwner = expectedOwner ?: return null
        val current = controlledBrowserOwner(packageInfo)
        if (!current() || !retainedOwner()) return null
        val snapshot = modern.libraryMirrorSnapshot(sourceId) ?: return null
        if (!current() || !retainedOwner() || snapshot.books.count { it.book.identity in selected } != selected.size) return null
        val added = modern.copyFavorites(selected, additionalAdmission = {
            if (!current() || !retainedOwner()) throw org.tsuyomi.source.extensionmanager.SourceProjectionException(org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.CANCELLED)
        })
        return if (modern.failure == null && current() && retainedOwner()) RemoteLibraryCopyResult(selected.size, added) else null
    }


    suspend fun addSelectedBook(detail: SourceBookDetail?, importedAt: Instant = Instant.now()): RemoteAddUiResult {
        val book = selectedBook
        if (detail == null || detail.summary.identity != book?.identity) return remoteLibrary.addLocalBook(book, importedAt)
        return remoteLibrary.addLocalBook(book, importedAt) { existing ->
            mergeLibraryBook(existing, detail.summary, importedAt, detailAuthoritative = true, sourceTags = detail.tags)
        }
    }

    suspend fun addSelectedBookToWebsite(importedAt: Instant = Instant.now()): RemoteAddUiResult {
        val book = selectedBook ?: return RemoteAddUiResult.Failure("book-not-selected")
        if (operationPackage?.sourcePolicy != null) {
            val lease = takeFavoriteAction(book.identity, true) ?: return RemoteAddUiResult.Failure("favorite-owner-retired")
            return when (val result = modern.setFavorite(book, true, lease, favoriteSelectionOwner(book))) {
                RemoteMutationUiResult.Confirmed -> RemoteAddUiResult.Confirmed
                RemoteMutationUiResult.CurrentStateObserved -> RemoteAddUiResult.CurrentStateObserved
                RemoteMutationUiResult.Unresolved -> RemoteAddUiResult.Unresolved
                RemoteMutationUiResult.Cancelled -> RemoteAddUiResult.Cancelled
                is RemoteMutationUiResult.Failure -> RemoteAddUiResult.Failure(result.safeCode)
            }
        }
        return remoteLibrary.addBookToWebsite(book, importedAt)
    }

    suspend fun removeSelectedBook(): Boolean = remoteLibrary.removeBook(selectedBook)

    suspend fun removeSelectedBookFromWebsite(importedAt: Instant = Instant.now()): RemoteMutationUiResult =
        selectedBook?.let { removeBookFromWebsite(it, importedAt) } ?: RemoteMutationUiResult.Failure("book-not-selected")

    suspend fun moveSelectedBookOnWebsite(targetId: String, targetName: String, importedAt: Instant = Instant.now(),
        displayOwner: (() -> Boolean)? = null): RemoteMutationUiResult =
        remoteLibrary.moveBookOnWebsite(selectedBook, targetId, targetName, importedAt, routeCurrent = displayOwner)

    suspend fun removeBookFromWebsite(book: SourceBookSummary, importedAt: Instant = Instant.now(),
        displayOwner: (() -> Boolean)? = null): RemoteMutationUiResult {
        if (operationPackage?.sourcePolicy == null) return remoteLibrary.removeBookFromWebsite(book, importedAt, routeCurrent = displayOwner)
        val lease = takeFavoriteAction(book.identity, false) ?: return RemoteMutationUiResult.Failure("favorite-owner-retired")
        val selection = favoriteSelectionOwner(book)
        return modern.setFavorite(book, false, lease) { selection() && displayOwner?.invoke() != false }
    }

    suspend fun removeBookForBatch(
        book: SourceBookSummary,
        expectedSessionRevision: String,
        importedAt: Instant = Instant.now(),
    ): BatchRemoteRemoveStep {
        val active = sessionOwner.active()
            ?: return BatchRemoteRemoveStep.NotAttempted("source-not-open")
        val pkg = active.packageInfo
        if (pkg.manifest.sourceId.value != book.identity.sourceId) {
            return BatchRemoteRemoveStep.NotAttempted("source-changed")
        }
        if (pkg.sourcePolicy == null) {
            return remoteLibrary.removeBookForBatch(book, expectedSessionRevision, importedAt)
        }
        return BatchRemoteRemoveStep.NotAttempted("unsupported-modern-batch-path")
    }

    suspend fun moveBookOnWebsite(book: SourceBookSummary, targetId: String, targetName: String, importedAt: Instant = Instant.now()): RemoteMutationUiResult =
        remoteLibrary.moveBookOnWebsite(book, targetId, targetName, importedAt)

    suspend fun listRemoteTargets(): RemoteTargetReadResult = remoteLibrary.listRemoteTargets()

    suspend fun refreshRemoteLibrarySnapshot(
        packageInfo: VerifiedHxpPackage,
        routeCurrent: (() -> Boolean)? = null,
        intent: SourceRequestIntent = SourceRequestIntent.FOLDER_PULL,
    ): RemoteLibrarySnapshotRefreshResult {
        if (packageInfo.sourcePolicy == null) return remoteLibrary.refreshRemoteLibrarySnapshot(packageInfo, routeCurrent, intent)
        val current = controlledBrowserOwner(packageInfo)
        if (!current()) return RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
        val refreshed = try {
            modern.pullFavorites(routeCurrent = routeCurrent)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            return RemoteLibrarySnapshotRefreshResult.Failure(modern.failure ?: "source-changed")
        }
        if (!current()) return RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
        val books = modern.favorites
        val failure = modern.failure ?: modern.favoriteSnapshotUnavailableReason
        return if (refreshed && failure == null && (books.isNotEmpty() || modern.favoritesKnownEmpty))
            RemoteLibrarySnapshotRefreshResult.Success(books, emptyList(), membershipComplete = modern.favoritesCompleteForDisplay)
        else RemoteLibrarySnapshotRefreshResult.Failure(failure ?: "incomplete")
    }


    suspend fun remoteMirrorSnapshot(packageInfo: VerifiedHxpPackage): org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot? {
        return if (packageInfo.sourcePolicy == null) remoteLibrary.remoteMirrorSnapshot(packageInfo)
        else modern.libraryMirrorSnapshot(packageInfo)
    }



    suspend fun retryRemoteMutation(
        book: SourceBookSummary? = selectedBook,
        importedAt: Instant = Instant.now(),
        expectedOperation: RemoteOperation? = null,
        options: SourceRemotePolicy?,
    ): RemoteMutationUiResult {
        val capturedBook = book ?: return RemoteMutationUiResult.Failure("book-not-selected")
        if (operationPackage?.sourcePolicy != null) {
            val capturedOptions = options ?: return RemoteMutationUiResult.Failure("favorite-owner-retired")
            return modern.reconcileFavorite(capturedBook, capturedOptions)
        }
        return remoteLibrary.retryRemoteMutation(capturedBook, importedAt, expectedOperation)
    }


    suspend fun acknowledgeUnresolved(identity: BookIdentity.Remote): Boolean {
        if (operationPackage?.sourcePolicy != null) return false
        return remoteLibrary.acknowledgeUnresolved(identity)
    }

    suspend fun remoteReconciliation(identity: BookIdentity.Remote): org.tsuyomi.shared.librarydomain.RemoteReconciliationRecord? {
        val active = sessionOwner.active() ?: return null
        return remoteLibrary.reconciliation(active.packageInfo, identity).takeIf { sessionOwner.active() == active }
    }



    suspend fun unresolvedReconciliations(sourceId: String, durableOwner: String) =
        library.unresolvedReconciliationsForSource(sourceId, durableOwner)

    suspend fun reopenWithStoredCredentials(): Boolean {
        val expectedPackage = sessionOwner.active()?.packageInfo ?: return false
        return when (sessionOwner.reopen()) {
            SourceSessionOpenResult.OPENED,
            SourceSessionOpenResult.ALREADY_OPEN -> {
                if (!sessionOwner.performWhenReady(expectedPackage) {}) return false
                refreshHomeCredentialPartition(persistCurrentPage = false)
                sessionOwner.performWhenReady(expectedPackage) {
                    home.invalidateSession()
                }
            }
            SourceSessionOpenResult.PACKAGE_CHANGED -> sessionOwner.performWhenReady(expectedPackage) {
                cancelPendingChapterWrites(expectedPackage.manifest.sourceId.value)
                requestCoalescer.cancelOwner(expectedPackage.manifest.sourceId.value)
                homeCachePartition = null
                home.invalidateSession()
                resetReadingState()
                remoteLibrary.reset()
            }
            SourceSessionOpenResult.UNAVAILABLE -> {
                sessionOwner.performForLatestRequest(expectedPackage) { sourceBecameUnavailable() }
                false
            }
            SourceSessionOpenResult.SUPERSEDED, null -> false
        }
    }

    suspend fun reopenAfterVerifiedPage(retainVerifiedHome: Boolean): Boolean {
        val expected = sessionOwner.active() ?: return false
        return reopenAfterVerifiedPage(retainVerifiedHome, expected)
    }

    internal suspend fun reopenAfterVerifiedPage(
        retainVerifiedHome: Boolean,
        expected: ActiveSourceSession,
        admission: (() -> Boolean)? = null,
    ): Boolean {
        if (admission?.invoke() == false) return false
        val expectedPackage = expected.packageInfo
        val replacement = ActiveSourceSession(expectedPackage, expected.ownerGeneration + 1)
        val result = sessionOwner.open(expectedPackage, forceReopen = true, expectedGeneration = expected.ownerGeneration)
        currentCoroutineContext().ensureActive()
        return when (result) {
            SourceSessionOpenResult.OPENED,
            SourceSessionOpenResult.ALREADY_OPEN,
            SourceSessionOpenResult.PACKAGE_CHANGED -> {
                val client = sessionOwner.clientFor(replacement) ?: return false
                fun current() = admission?.invoke() != false && sessionOwner.clientFor(replacement) === client
                if (!current()) return false
                if (result != SourceSessionOpenResult.PACKAGE_CHANGED)
                    refreshHomeCredentialPartition(persistCurrentPage = retainVerifiedHome, admission = ::current)
                currentCoroutineContext().ensureActive()
                if (!current()) return false
                var published = false
                sessionOwner.performWithCurrentClient(replacement, client) {
                    if (admission?.invoke() != false) {
                        if (result == SourceSessionOpenResult.PACKAGE_CHANGED) {
                            requestCoalescer.cancelOwner(expectedPackage.manifest.sourceId.value)
                            homeCachePartition = null
                            home.invalidateSession()
                            resetReadingState()
                            remoteLibrary.reset()
                        } else if (retainVerifiedHome) home.retainVerifiedPageAfterSessionRenewal()
                        else home.invalidateSession()
                        published = true
                    }
                }
                published
            }
            SourceSessionOpenResult.UNAVAILABLE -> {
                if (admission?.invoke() != false) sessionOwner.performForLatestRequest(expectedPackage) {
                    if (sessionOwner.generation == replacement.ownerGeneration && admission?.invoke() != false)
                        sourceBecameUnavailable()
                }
                false
            }
            SourceSessionOpenResult.SUPERSEDED -> false
        }
    }

    /** A restored back-stack argument alone cannot prove a write completed before process death. */
    internal suspend fun committedReaderTarget(snapshot: SourceFlowSnapshot): Boolean {
        val saved = snapshotStore.read(snapshot.book.identity.sourceId) ?: return false
        return saved.book.identity == snapshot.book.identity && saved.handoverGeneration == snapshot.handoverGeneration &&
            saved.chapter?.chapterId == snapshot.chapter?.chapterId && saved.fragment == snapshot.fragment &&
            (snapshot.selectionId == null || saved.selectionId == snapshot.selectionId)
    }

    suspend fun restoreFor(
        target: SourceRestorationTarget,
        packageInfo: VerifiedHxpPackage,
        routeSelection: SourceFlowSnapshot?,
    ) {
        if (routeSelection != null && routeSelection.book.identity.sourceId != packageInfo.manifest.sourceId.value)
            throw wrongDetailIdentity()
        if (!controlledBrowserOwner(packageInfo)()) when (open(packageInfo)) {
            SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED -> return
            else -> Unit
        }
        if (target == SourceRestorationTarget.SESSION) return
        val generation = selectionGeneration
        val lease = captureSourceSessionLease(packageInfo.manifest.sourceId.value) ?: return
        if (lease.active.packageInfo.packageSha256 != packageInfo.packageSha256) return
        if (routeSelection == null && target != SourceRestorationTarget.READER && selectedBook != null) return
        val snapshot = routeSelection ?: snapshotStore.read(packageInfo.manifest.sourceId.value) ?: return
        if (!SourceGatewayFactory.admitsSavedNavigation(applicationContext, packageInfo, snapshot.handoverGeneration)) return
        if (selectionGeneration != generation || !hasCurrentSourceSession(lease)) return
        when (target) {
            SourceRestorationTarget.SESSION -> Unit
            SourceRestorationTarget.DETAIL -> if (selectedBook?.identity != snapshot.book.identity) beginDetailSelection(snapshot.book)
            SourceRestorationTarget.DIRECTORY -> if (selectedBook == null) prepareBook(snapshot.book)
            SourceRestorationTarget.READER -> if (selectedBook == null || selectedChapter == null ||
                (routeSelection != null && (selectedBook?.identity != snapshot.book.identity || selectedChapter != snapshot.chapter))) {
                beginDetailSelection(snapshot.book)
                snapshot.chapter?.let { selectChapter(it) }
            }
        }
        if (target == SourceRestorationTarget.READER && snapshot.selectionId != null) readerSelectionId = snapshot.selectionId
    }

    fun resetHomeState() {
        home.reset()
    }

    suspend fun loadHome(
        selectedFilters: Map<String, String>,
        cursor: String? = null,
        offlineOnly: Boolean = false,
        useNormalizedCache: Boolean = true,
        useTransportCache: Boolean = useNormalizedCache,
        current: () -> Boolean = { true },
    ): Result<SourceHomePage> {
        val partition = homeCachePartition
        var cachedContinuation: SourceHomePage? = null
        if (!current()) throw CancellationException("Home query retired")
        if (useNormalizedCache && partition != null) {
            var missingMediaPurpose = false
            val cached = withContext(Dispatchers.IO) {
                normalizedStore.readHome(
                    sourceId = partition.sourceId,
                    packageRevision = partition.packageRevision,
                    credentialRevision = partition.credentialRevision,
                    selectedFilters = selectedFilters,
                    cursor = cursor,
                    onMissingMediaPurpose = { missingMediaPurpose = true },
                )
            }
            if (cached != null) {
                if (!current()) throw CancellationException("Home query retired")
                if (missingMediaPurpose) home.markCachedMediaPurposeMissing(cached,
                    requestedFilters = selectedFilters, allowReplay = !offlineOnly)
                if (homeCachePartition != partition) return Result.failure(sessionSupersededException())
                if (!missingMediaPurpose || cursor == null || offlineOnly) return Result.success(cached)
                // Upgrade this exact continuation before appending it, not the displayed first page.
                // Retained classified transport responses remain eligible for the current parser.
                cachedContinuation = cached
            }
        }
        val lease = (if (offlineOnly) captureSourceSessionLease(partition?.sourceId)
            else captureSourceNetworkLease(partition?.sourceId)) ?: return if (
                cachedContinuation != null && homeCachePartition == partition && current()
            ) Result.success(cachedContinuation) else Result.failure(sourceNotOpenException())
        if (partition != null && lease.active.packageInfo.packageSha256 != partition.packageRevision) {
            return Result.failure(sessionSupersededException())
        }
        val admission: suspend () -> Unit = {
            if (offlineOnly) requireCurrentSourceSession(lease) else admitSourceRead(lease)
            if (!current()) throw CancellationException("Home query retired")
        }
        return try {
            admission()
            val page = withSourceReadRefresh(enabled = cachedContinuation == null && !useTransportCache && !offlineOnly) {
                lease.client.home(selectedFilters, cursor, offlineOnly, admission = admission.takeUnless { offlineOnly })
            }
            admission()
            home.markMediaPurposeVerified(page)
            partition?.let { expected -> refreshHomeCredentialPartition(expected, current) }?.let { activePartition ->
                admission()
                writeNormalized(lease) { commit ->
                    val publish: suspend (() -> Unit) -> Unit = { replace ->
                        commit {
                            if (!current()) throw CancellationException("Home query retired")
                            replace()
                        }
                    }
                    normalizedStore.writeHome(
                        sourceId = activePartition.sourceId,
                        packageRevision = activePartition.packageRevision,
                        credentialRevision = activePartition.credentialRevision,
                        selectedFilters = selectedFilters,
                        cursor = cursor,
                        page = page,
                        commit = publish,
                    )
                    if (page.selectedFilters != selectedFilters) {
                        normalizedStore.writeHome(
                            sourceId = activePartition.sourceId,
                            packageRevision = activePartition.packageRevision,
                            credentialRevision = activePartition.credentialRevision,
                            selectedFilters = page.selectedFilters,
                            cursor = cursor,
                            page = page,
                            commit = publish,
                        )
                    }
                }
                admission()
            }
            Result.success(page)
        } catch (error: SourceException) {
            if (!current()) throw CancellationException("Home query retired")
            val retained = cachedContinuation
            if (retained != null && homeCachePartition == partition && hasCurrentSourceSession(lease)) {
                Result.success(retained)
            } else Result.failure(error)
        }
    }

    suspend fun homeVerifiedPageRequestUrl(): String? {
        val lease = captureSourceNetworkLease() ?: return null
        val filters = home.selectedFilters
        return sourceOrNull {
            admitSourceRead(lease)
            lease.client.homeRequestUrl(filters, cursor = null).also { admitSourceRead(lease) }
        }
            ?.takeIf { hasCurrentSourceSession(lease) }
    }

    suspend fun homeVerifiedPage(snapshot: CapturedVerifiedPage): Boolean {
        val lease = captureSourceNetworkLease() ?: return false
        val filters = home.selectedFilters
        return try {
            admitSourceRead(lease)
            val page = lease.client.homeVerifiedPage(filters, cursor = null, snapshot = snapshot, admission = { admitSourceRead(lease) })
            admitSourceRead(lease)
            performWithCurrentSourceSession(lease) { home.acceptVerifiedPage(page) }
        } catch (error: SourceException) {
            performWithCurrentSourceSession(lease) {
                home.rejectVerifiedPage(SourceHomeFailure(error.code, error.diagnostic.safeCode))
            }
            false
        }
    }

    suspend fun detailVerifiedPageRequestUrl(): String? {
        val book = selectedBook ?: return null
        val generation = selectionGeneration
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return null
        return sourceOrNull {
            admitSourceRead(lease)
            lease.client.detailRequestUrl(book.identity.remoteBookId).also { admitSourceRead(lease) }
        }
            ?.takeIf { matchesSelection(book, generation) && hasCurrentSourceSession(lease) }
    }

    suspend fun detailVerifiedPage(snapshot: CapturedVerifiedPage): Boolean {
        val book = selectedBook ?: return false
        val generation = selectionGeneration
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return false
        if (!performWithCurrentSourceSession(lease) { detailState = SourceBookState.Loading }) return false
        val result = try {
            admitSourceRead(lease)
            val detail = lease.client.detailVerifiedPage(book.identity.remoteBookId, snapshot, admission = { admitSourceRead(lease) })
            if (detail.summary.identity != book.identity) throw wrongDetailIdentity()
            admitSourceRead(lease)
            if (!matchesSelection(book, generation)) return false
            val fetchedAt = clockEpochMillis()
            writeNormalized(lease) { commit ->
                normalizedStore.writeDetail(
                    detail = detail,
                    authority = normalizedAuthority(book.identity.sourceId),
                    packageRevision = lease.active.packageInfo.packageSha256,
                    fetchedAtEpochMillis = fetchedAt,
                    commit = commit,
                )
            }
            admitSourceRead(lease)
            if (!matchesSelection(book, generation)) return false
            adoptDetail(detail, lease) {
                if (!matchesSelection(book, generation)) throw sessionSupersededException()
            }
            if (selectedBook?.identity == book.identity) detailFetchedAtEpochMillis = fetchedAt
            SourceBookState.Content(detail)
        } catch (error: SourceException) {
            if (!matchesSelection(book, generation) || !hasCurrentSourceSession(lease)) return false
            SourceBookState.Failure(error.code, error.diagnostic)
        }
        return matchesSelection(book, generation) &&
            performWithCurrentSourceSession(lease) {
                detailState = result
                if (result !is SourceBookState.Content) detailFetchedAtEpochMillis = null
            } && result is SourceBookState.Content
    }

    suspend fun directoryVerifiedPageRequestUrl(): String? {
        val book = selectedBook ?: return null
        val generation = selectionGeneration
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return null
        return sourceOrNull {
            admitSourceRead(lease)
            lease.client.directoryRequestUrl(book.identity.remoteBookId).also { admitSourceRead(lease) }
        }
            ?.takeIf { matchesSelection(book, generation) && hasCurrentSourceSession(lease) }
    }

    suspend fun directoryVerifiedPage(snapshot: CapturedVerifiedPage): Boolean {
        val book = selectedBook ?: return false
        val generation = selectionGeneration
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return false
        val directoryGeneration = directoryReadGeneration.incrementAndGet()
        if (!performWithCurrentSourceSession(lease) {
                if (directoryReadGeneration.get() == directoryGeneration) directoryState = SourceBookState.Loading
            }) return false
        var fetchedAt: Long? = null
        val result = try {
            admitSourceRead(lease)
            val directory = lease.client.directoryVerifiedPage(book.identity.remoteBookId, snapshot, admission = { admitSourceRead(lease) })
            requireDirectoryIdentity(book, directory)
            admitSourceRead(lease)
            if (!matchesSelection(book, generation) || directoryReadGeneration.get() != directoryGeneration) return false
            val recordedAt = clockEpochMillis()
            writeNormalized(lease) { commit ->
                normalizedStore.writeDirectory(
                    directory = directory,
                    authority = normalizedAuthority(book.identity.sourceId),
                    fetchedAtEpochMillis = recordedAt,
                    commit = commit,
                )
            }
            admitSourceRead(lease)
            fetchedAt = recordedAt
            SourceBookState.Content(directory)
        } catch (error: SourceException) {
            if (!matchesSelection(book, generation) || !hasCurrentSourceSession(lease)) return false
            SourceBookState.Failure(error.code, error.diagnostic)
        }
        return matchesSelection(book, generation) &&
            directoryReadGeneration.get() == directoryGeneration &&
            performWithCurrentSourceSession(lease) {
                if (directoryReadGeneration.get() == directoryGeneration && matchesSelection(book, generation)) {
                    directoryState = result
                    directoryFetchedAtEpochMillis = if (result is SourceBookState.Content) fetchedAt else null
                }
            } && result is SourceBookState.Content
    }


    internal suspend fun retainedSummary(identity: BookIdentity.Remote): SourceBookSummary? {
        val lease = captureSourceSessionLease(identity.sourceId) ?: return null
        val authority = normalizedAuthority(identity.sourceId)
        val generation = selectionGeneration
        val retirement = modern.readRetirement
        val summary = withContext(Dispatchers.IO) {
            normalizedStore.readDetailForRestore(identity, authority, lease.active.packageInfo.packageSha256,
                requirePackageRevision = lease.active.packageInfo.sourcePolicy != null)?.summary
        }
        return summary?.takeIf { generation == selectionGeneration && retirement == modern.readRetirement &&
            hasCurrentSourceSession(lease) && normalizedAuthority(identity.sourceId) == authority }
    }

    internal fun seedProgress(progress: ReadingProgress?) {
        if (progress != null && progress.locator.document.book == selectedBook?.identity) {
            selectedReadingProgress = progress
            progressKnown = true
        }
    }

    internal suspend fun seedCachedDetailForNavigation(
        book: SourceBookSummary,
        packageInfo: VerifiedHxpPackage,
        current: () -> Boolean,
    ) {
        if (!current() || selectedBook?.identity != book.identity) return
        val generation = selectionGeneration
        val dirGen = directoryReadGeneration.get()
        val active = sessionOwner.active()
        val lease = captureSourceSessionLease(book.identity.sourceId)
        val authority = normalizedAuthority(book.identity.sourceId)
        val retirement = modern.readRetirement
        val effectiveOffline = !isOnlineCheck()
        val onlinePackage = if (effectiveOffline) null else active?.packageInfo
            ?.takeIf { it.manifest.sourceId.value == book.identity.sourceId }
        val (cachedDetail, timedDirectory) = withContext(Dispatchers.IO) {
            coroutineScope {
                val detailTask = async {
                    val enabled = library.sourceRemotePolicy(book.identity.sourceId)?.sourceEnabled != false
                    val activePkg = onlinePackage?.takeIf { enabled }
                    normalizedStore.readDetailForRestore(
                        identity = book.identity,
                        authority = authority,
                        expectedPackageRevision = activePkg?.packageSha256,
                        requirePackageRevision = activePkg?.sourcePolicy != null,
                    )
                }
                val directoryTask = async {
                    normalizedStore.readTimedDirectory(book.identity, authority)?.takeIf { it.value.bookIdentity == book.identity }
                }
                detailTask.await() to directoryTask.await()
            }
        }
        if (!current() || !matchesSelection(book, generation) || directoryReadGeneration.get() != dirGen ||
            !hasCurrentCacheOwner(book.identity.sourceId, active, lease, authority) || modern.readRetirement != retirement) {
            return
        }
        seededDetailNavigation = SeededDetailNavigation(
            identity = book.identity,
            selectionGeneration = generation,
            directoryGeneration = dirGen,
            authority = authority,
            retirement = retirement,
            offlineOnly = effectiveOffline,
            onlinePackageSha256 = onlinePackage?.packageSha256,
            cachedDetail = cachedDetail,
            timedDirectory = timedDirectory,
        )
        val owner = operationPackage?.takeIf { it.packageSha256 == packageInfo.packageSha256 }?.let(::controlledBrowserOwner)
        cachedDetail?.currentDetail?.let { detail ->
            detailContentOwner = owner
            detailState = SourceBookState.Content(detail)
            detailFetchedAtEpochMillis = cachedDetail.fetchedAtEpochMillis
        }
        timedDirectory?.let { entry ->
            directoryContentOwner = owner
            directoryState = SourceBookState.Content(entry.value)
            directoryFetchedAtEpochMillis = entry.fetchedAtEpochMillis
        }
    }

    /** The route owns the durable summary until its entry load commits the complete selection. */
    internal fun beginDetailSelection(book: SourceBookSummary) {
        beginBookSelection(book, captureSourceSessionLease(book.identity.sourceId))
    }

    private fun beginBookSelection(book: SourceBookSummary, lease: SourceSessionLease?) {
        if (selectedBook?.identity == book.identity) {
            // Even an A → A route change retires the older entry's pending publications.
            if (detailContentOwner?.invoke() == false || directoryContentOwner?.invoke() == false) selectedBook = null
            else selectionGeneration++
        }
        bindBook(book, lease)
    }

    /** Home, Search and Library can own a summary before Detail opens the exact source session. */
    internal fun beginSummarySelection(book: SourceBookSummary, packageInfo: VerifiedHxpPackage, progress: ReadingProgress?) {
        if (!controlledBrowserOwner(packageInfo)()) {
            resetReadingState()
            bindBook(book, null)
            readingHandoverGeneration = SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo)
        } else beginDetailSelection(book)
        seedProgress(progress)
    }

    private fun bindBook(book: SourceBookSummary, lease: SourceSessionLease?) {
        seededDetailNavigation = null
        navigationSaveFailed = false
        clearPreparedResumeLoad()
        progressKnown = false
        completedChaptersKnown = false
        val nextHandover = lease?.let { SourceGatewayFactory.ownerGeneration(applicationContext, it.active.packageInfo) }
        val ownerChanged = selectedBook?.identity != book.identity ||
            (lease != null && readingHandoverGeneration != nextHandover) ||
            detailContentOwner?.invoke() == false ||
            directoryContentOwner?.invoke() == false
        if (ownerChanged) {
            selectionGeneration += 1
            directoryReadGeneration.incrementAndGet()
            modern.clearRetiredFavoriteTarget()
            detailState = SourceBookState.Loading
            detailFetchedAtEpochMillis = null
            detailContentOwner = null
            directoryState = SourceBookState.Loading
            directoryFetchedAtEpochMillis = null
            directoryContentOwner = null
            selectedChapter = null
            readerSelectionId = null
            completedChapterIds = emptySet()
            selectedReadingProgress = null
        }
        selectedBook = book
        readingHandoverGeneration = nextHandover
        remoteLibrary.beginSelection(book.identity)
        selectionPending = true
        snapshotPending = true
    }

    suspend fun prepareBook(book: SourceBookSummary, admission: (() -> Unit)? = null) {
        val context = currentCoroutineContext()
        context.ensureActive()
        admission?.invoke()
        val active = sessionOwner.active()
        val lease = captureSourceSessionLease(book.identity.sourceId)
        val retirement = modern.readRetirement
        bindBook(book, lease)
        val generation = selectionGeneration
        fun admit() {
            context.ensureActive()
            admission?.invoke()
            if (sessionOwner.active() != active || modern.readRetirement != retirement ||
                lease?.let { !hasCurrentSourceSession(it) } == true || !matchesSelection(book, generation))
                throw CancellationException("Book selection retired")
        }
        persistSelection(book, lease)
        admit()
        hydrateSelection(book, ::admit)
        modern.restoreKnownFavorite(book.identity)
        admit()
    }

    private suspend fun persistSelection(book: SourceBookSummary, lease: SourceSessionLease?, chapter: SourceChapter? = null,
        fragment: String? = null, selectionId: String? = readerSelectionId.takeIf { chapter != null }): Boolean {
        val generation = selectionGeneration
        val retirement = modern.readRetirement
        val custody = lease?.let { SourceGatewayFactory.savedNavigationGeneration(applicationContext, it.active.packageInfo) }
        val target = SourceFlowSnapshot(book, chapter, custody, fragment, selectionId)
        fun current() = latestSnapshot === target && generation == selectionGeneration && retirement == modern.readRetirement &&
            (lease == null || hasCurrentSourceSession(lease))
        latestSnapshot = target
        snapshotPending = true
        if (!current()) return false
        try {
            // DataStore orders an already irreversible edit before the newly accepted write. Only
            // the latest target can acknowledge the write or clear its recovery warning.
            snapshotStore.saveBook(book, custody, chapter, fragment, selectionId, ::current)
            if (!current()) return false
            snapshotPending = false
            navigationSaveFailed = false
            return true
        } catch (_: java.io.IOException) {
            if (current()) {
                navigationSaveFailed = true
                snapshotPending = true
            }
            return false
        }
    }

    // Detail can already display its cache while its selection job is still reading Room.
    // That job belongs to Detail and may be cancelled when Reader replaces it.
    internal suspend fun forumResumeLocator(book: SourceBookSummary): ReaderLocator? {
        val generation = selectionGeneration
        if (!matchesSelection(book, generation)) throw CancellationException("Forum selection retired")
        if (progressKnown) return selectedReadingProgress?.locator
        val progress = library.progress(book.identity)
        currentCoroutineContext().ensureActive()
        if (!matchesSelection(book, generation)) throw CancellationException("Forum selection retired")
        return (if (progressKnown) selectedReadingProgress else progress)?.locator
    }

    private suspend fun hydrateSelection(book: SourceBookSummary, admit: () -> Unit) = coroutineScope {
        launch {
            val progress = library.progress(book.identity)
            admit()
            selectedReadingProgress = progress
            progressKnown = true
        }
        launch {
            val completed = library.completedChapterIds(book.identity)
            admit()
            completedChapterIds = completed
            completedChaptersKnown = true
        }
        remoteLibrary.refreshSelection(book)
        admit()
    }.also {
        admit()
        selectionPending = false
    }

    /** The mirror already has the book identity. Resolve only its missing artwork, never its membership. */
    internal suspend fun favoriteCover(book: SourceBookSummary, packageInfo: VerifiedHxpPackage, current: () -> Boolean): SourceBookSummary? {
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return null
        if (lease.active.packageInfo.packageSha256 != packageInfo.packageSha256 ||
            lease.active.packageInfo.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) return null
        fun admit() { if (!current()) throw CancellationException("Favorite cover retired") }
        return try {
            admit()
            val detail = loadDetail(book, offlineOnly = false, lease = lease, admission = ::admit,
                useRetainedDetail = { retained -> retained.summary.let {
                    !it.coverUrl.isNullOrBlank() && (it.coverUrl != book.coverUrl || it.coverPurpose != book.coverPurpose || it.canonicalUrl != book.canonicalUrl)
                } })
            admit()
            detail.summary.takeIf { it.identity == book.identity && !it.coverUrl.isNullOrBlank() }?.let {
                book.copy(coverUrl = it.coverUrl, coverPurpose = it.coverPurpose, canonicalUrl = it.canonicalUrl)
            }
        } catch (_: SourceException) { null }
    }


    suspend fun selectBook(book: SourceBookSummary, offlineOnly: Boolean = false) {
        prepareBook(book)
        val generation = selectionGeneration
        if (!matchesSelection(book, generation)) return
        val result = requestDetail(book, offlineOnly)
        if (matchesSelection(book, generation)) detailState = result
    }

    suspend fun requestDetail(
        book: SourceBookSummary = requireNotNull(selectedBook) { "Book is not selected" },
        offlineOnly: Boolean = false,
        refreshMetadata: Boolean = false,
        cacheChecked: Boolean = false,
        onAdmitted: (SourceBookDetail) -> Unit = {},
        current: () -> Boolean = { true },
        onFailure: (SourceException) -> Unit = {},
    ): SourceBookState<SourceBookDetail> = SourceReadTrace.operation(SourceReadTrace.Operation.DETAIL) {
        SourceReadTrace.read(SourceReadTrace.Operation.DETAIL) {
            requestDetailBody(book, offlineOnly, refreshMetadata, cacheChecked, onAdmitted, current, onFailure)
        }
    }

    private suspend fun requestDetailBody(
        book: SourceBookSummary,
        offlineOnly: Boolean,
        refreshMetadata: Boolean,
        cacheChecked: Boolean,
        onAdmitted: (SourceBookDetail) -> Unit,
        current: () -> Boolean,
        onFailure: (SourceException) -> Unit,
    ): SourceBookState<SourceBookDetail> {
        val generation = selectionGeneration
        val initialIdentity = selectedBook?.identity
        fun admit() {
            val identity = selectedBook?.identity
            if (!current() || generation != selectionGeneration || identity != initialIdentity && identity != book.identity)
                throw CancellationException("Detail selection retired")
        }
        admit()
        val effectiveOffline = offlineOnly || !isOnlineCheck()
        val lease = if (effectiveOffline) null else {
            captureSourceNetworkLease(book.identity.sourceId) ?: run {
                val error = sourceNotOpenException()
                return SourceBookState.Failure(error.code, error.diagnostic)
            }
        }
        return try {
            val detail = loadDetail(book, effectiveOffline, lease, refreshMetadata, admission = ::admit, cacheChecked = cacheChecked)
            if (detail.summary.identity != book.identity) throw wrongDetailIdentity()
            lease?.let { admitSourceRead(it) }
            adoptDetail(detail, lease, onAdmitted, ::admit)
            lease?.let { admitSourceRead(it) }
            admit()
            SourceBookState.Content(detail)
        } catch (error: SourceException) {
            admit()
            onFailure(error)
            SourceBookState.Failure(error.code, error.diagnostic)
        }
    }

    suspend fun requestDirectory(
        book: SourceBookSummary = requireNotNull(selectedBook) { "Book is not selected" },
        offlineOnly: Boolean = false,
        current: () -> Boolean = { true },
        onFailure: (SourceException) -> Unit = {},
    ): SourceBookState<SourceDirectory> = SourceReadTrace.operation(SourceReadTrace.Operation.DIRECTORY) {
        SourceReadTrace.read(SourceReadTrace.Operation.DIRECTORY) { requestDirectoryBody(book, offlineOnly, onFailure, current = current) }
    }

    internal fun readerDirectory(identity: BookIdentity.Remote): SourceDirectory? =
        (directoryState as? SourceBookState.Content)?.value
            ?.takeIf { it.bookIdentity == identity && directoryContentOwner?.invoke() != false }

    internal suspend fun requestReaderDirectory(
        book: SourceBookSummary,
        chapter: SourceChapter,
        offlineOnly: Boolean,
        current: () -> Boolean,
    ): SourceDirectory? {
        val generation = selectionGeneration
        val context = currentCoroutineContext()
        fun admit() {
            context.ensureActive()
            if (!matchesSelection(book, generation) || !current()) throw CancellationException("Reader directory retired")
        }
        admit()
        // Continue may have mounted an exact body without a directory. Prefer its owned disk TOC.
        val local = requestDirectoryBody(book, offlineOnly = true, onFailure = {}, readerAdmission = ::admit)
        admit()
        if (local is SourceBookState.Content && local.value.chapters.any { it.chapterId == chapter.chapterId }) return local.value
        if (offlineOnly) return null
        val previousRead = directoryReadGeneration.get()
        val descriptor = try { searchDescriptor() } catch (_: SourceException) { return null }
        admit()
        if (descriptor?.directoryAvailable == false) return null
        val proven = modern.retainedReaderDirectory(book.identity, chapter)
        admit()
        readerDirectory(book.identity)?.takeIf { it.chapters.any { row -> row.chapterId == chapter.chapterId } }?.let { return it }
        if (directoryReadGeneration.get() != previousRead) return null
        if (proven != null) return proven
        val result = SourceReadTrace.operation(SourceReadTrace.Operation.DIRECTORY) {
            SourceReadTrace.read(SourceReadTrace.Operation.DIRECTORY) {
                requestDirectoryBody(book, offlineOnly, onFailure = {}, readerAdmission = ::admit)
            }
        }
        admit()
        return (result as? SourceBookState.Content)?.value?.takeIf { readerDirectory(book.identity) == it }
    }

    private suspend fun requestDirectoryBody(
        book: SourceBookSummary,
        offlineOnly: Boolean,
        onFailure: (SourceException) -> Unit,
        readerAdmission: (() -> Unit)? = null,
        current: () -> Boolean = { true },
    ): SourceBookState<SourceDirectory> {
        val generation = selectionGeneration
        val effectiveOffline = offlineOnly || !isOnlineCheck()
        val directoryGeneration = directoryReadGeneration.incrementAndGet()
        fun admit() {
            if (!current() || directoryGeneration != directoryReadGeneration.get() || generation != selectionGeneration)
                throw CancellationException("Directory request retired")
            readerAdmission?.invoke()
        }
        admit()
        val lease = if (effectiveOffline) null else {
            captureSourceNetworkLease(book.identity.sourceId) ?: run {
                val error = sourceNotOpenException()
                return SourceBookState.Failure(error.code, error.diagnostic)
            }
        }
        val result = try {
            SourceBookState.Content(withSourceReadRefresh(enabled = !effectiveOffline) {
                loadDirectory(book, effectiveOffline, lease,
                    admitDirectoryRead = ::admit,
                    observationCurrent = {
                        directoryGeneration == directoryReadGeneration.get() && matchesSelection(book, generation)
                    },
                    directoryGeneration = directoryGeneration)
            })
        } catch (error: SourceException) {
            admit()
            onFailure(error)
            SourceBookState.Failure(error.code, error.diagnostic)
        }
        admit()
        if (readerAdmission != null && result is SourceBookState.Failure) return result
        if (matchesSelection(book, generation) && directoryGeneration == directoryReadGeneration.get()) {
            val retained = directoryState as? SourceBookState.Content
            val publication = if (result is SourceBookState.Failure && retained?.value?.bookIdentity == book.identity) retained else result
            val published = if (lease == null) {
                if (directoryGeneration == directoryReadGeneration.get()) {
                    directoryState = publication
                    true
                } else false
            } else {
                var updated = false
                val sessionOk = performWithCurrentSourceSession(lease) {
                    if (directoryGeneration == directoryReadGeneration.get() && matchesSelection(book, generation)) {
                        directoryState = publication
                        updated = true
                    }
                }
                if (!sessionOk) {
                    val error = sessionSupersededException()
                    return SourceBookState.Failure(error.code, error.diagnostic)
                }
                updated
            }
            if (published && result is SourceBookState.Content) {
                directoryContentOwner = operationPackage?.let(::controlledBrowserOwner)
            }
        }
        return result
    }

    suspend fun loadDirectory(offlineOnly: Boolean = false) {
        val book = selectedBook ?: return
        val generation = selectionGeneration
        val effectiveOffline = offlineOnly || !isOnlineCheck()
        prepareDetail(book.identity, offlineOnly = effectiveOffline)
        if (!matchesSelection(book, generation)) return
        val previous = (directoryState as? SourceBookState.Content)?.takeIf {
            it.value.bookIdentity == book.identity && directoryContentOwner?.invoke() != false
        }
        if (previous == null) directoryState = SourceBookState.Loading
        val beforeRead = directoryReadGeneration.get()
        val result = requestDirectory(book, effectiveOffline)
        if (matchesSelection(book, generation) && directoryReadGeneration.get() == beforeRead + 1) {
            directoryState = if (result is SourceBookState.Failure && previous != null) previous else result
        }
    }


    suspend fun prepareDetail(
        identity: BookIdentity.Remote,
        offlineOnly: Boolean = false,
        entryScope: CoroutineScope? = null,
        onSelectionReady: () -> Unit = {},
        onDetail: (SourceBookDetail) -> Unit = {},
        onDirectory: (SourceDirectory) -> Unit = {},
        admission: () -> Unit = {},
    ): Boolean = coroutineScope {
        admission()
        val detailInvalid = detailContentOwner?.invoke() == false
        val directoryInvalid = directoryContentOwner?.invoke() == false
        if (detailInvalid) {
            detailState = SourceBookState.Loading
            detailFetchedAtEpochMillis = null
        }
        if (directoryInvalid) {
            directoryState = SourceBookState.Loading
            directoryFetchedAtEpochMillis = null
        }
        val active = sessionOwner.active()
        val lease = captureSourceSessionLease(identity.sourceId)
        val authority = normalizedAuthority(identity.sourceId)
        val retirement = modern.readRetirement
        val context = currentCoroutineContext()
        val ownerContext = entryScope?.coroutineContext ?: context
        var expectedGeneration = selectionGeneration
        var expectedIdentity = selectedBook?.identity
        val currentBook = selectedBook?.takeIf { it.identity == identity }
        val effectiveOffline = offlineOnly || !isOnlineCheck()
        val onlinePackage = if (effectiveOffline) null else active?.packageInfo?.takeIf { it.manifest.sourceId.value == identity.sourceId }
        fun checkRetainedOwner(targetContext: kotlin.coroutines.CoroutineContext) {
            targetContext.ensureActive()
            admission()
            if (!hasCurrentCacheOwner(identity.sourceId, active, lease, authority) || modern.readRetirement != retirement ||
                selectionGeneration != expectedGeneration || selectedBook?.identity != expectedIdentity)
                throw CancellationException("Detail cache restoration retired")
        }
        fun admit() = checkRetainedOwner(context)
        fun admitDetached() = checkRetainedOwner(ownerContext)
        var directoryGeneration = directoryReadGeneration.get()
        admit()
        val seeded = seededDetailNavigation?.takeIf {
            !detailInvalid &&
                !directoryInvalid &&
                it.identity == identity &&
                it.selectionGeneration == expectedGeneration &&
                it.directoryGeneration == directoryGeneration &&
                it.authority == authority &&
                it.retirement == retirement &&
                it.offlineOnly == effectiveOffline &&
                it.onlinePackageSha256 == onlinePackage?.packageSha256
        }
        seededDetailNavigation = null
        fun publishDirectory(cached: TimedSourceCacheEntry<SourceDirectory>?) {
            val directory = cached?.value ?: return
            admit()
            if (directoryReadGeneration.get() != directoryGeneration) return
            directoryState = SourceBookState.Content(directory)
            directoryFetchedAtEpochMillis = cached.fetchedAtEpochMillis
            directoryContentOwner = operationPackage?.let(::controlledBrowserOwner)
            onDirectory(directory)
        }
        val selectionRead = if (selectionPending && currentBook != null) (entryScope ?: this).async {
            hydrateSelection(currentBook, if (entryScope != null) ::admitDetached else ::admit)
        } else null
        val directoryRead = if (seeded != null) {
            if (currentBook != null) publishDirectory(seeded.timedDirectory)
            null
        } else {
            async {
                val cached = withContext(Dispatchers.IO) {
                    normalizedStore.readTimedDirectory(identity, authority)?.takeIf { it.value.bookIdentity == identity }
                }
                if (currentBook != null) publishDirectory(cached)
                cached
            }
        }
        val cachedDetail = if (seeded != null) {
            seeded.cachedDetail
        } else {
            withContext(Dispatchers.IO) {
                val activePackage = onlinePackage?.takeUnless { library.sourceRemotePolicy(identity.sourceId)?.sourceEnabled == false }
                normalizedStore.readDetailForRestore(
                    identity = identity,
                    authority = authority,
                    expectedPackageRevision = activePackage?.packageSha256,
                    requirePackageRevision = activePackage?.sourcePolicy != null,
                )
            }
        }
        admit()
        val detail = cachedDetail?.currentDetail
        val summary = detail?.summary ?: currentBook ?: cachedDetail?.summary ?: return@coroutineScope false
        if (currentBook == null) {
            val generationBeforeBind = directoryReadGeneration.get()
            bindBook(summary, lease)
            expectedGeneration = selectionGeneration
            expectedIdentity = identity
            if (generationBeforeBind == directoryGeneration) {
                directoryGeneration = directoryReadGeneration.get()
            }
            admit()
        }
        if (detail != null) {
            detailContentOwner = operationPackage?.let(::controlledBrowserOwner)
            if (selectedBook != summary) snapshotPending = true
            selectedBook = summary
            detailState = SourceBookState.Content(detail)
            detailFetchedAtEpochMillis = cachedDetail.fetchedAtEpochMillis
            onDetail(detail)
        } else if (cachedDetail != null) {
            detailState = SourceBookState.Loading
            detailFetchedAtEpochMillis = null
        }
        val timedDirectory = if (directoryRead != null) directoryRead.await() else seeded?.timedDirectory
        if (currentBook == null) publishDirectory(timedDirectory)
        admit()
        val directory = timedDirectory?.value
        val pending = selectionRead != null || selectionPending
        val snapshot = snapshotPending
        if (pending) {
            (entryScope ?: this).launch {
                try {
                    if (matchesSelection(summary, expectedGeneration) && sessionOwner.active() == active &&
                        modern.readRetirement == retirement && lease?.let { hasCurrentSourceSession(it) } != false) {
                        modern.restoreKnownFavorite(identity)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SourceException) {
                } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                } catch (_: StorageException) {
                } catch (_: java.io.IOException) {
                } catch (_: android.database.sqlite.SQLiteException) {
                }
            }
        }
        if (entryScope != null && (detail != null || directory != null)) {
            entryScope.launch {
                try {
                    if (pending) {
                        if (selectionRead != null) selectionRead.await() else hydrateSelection(summary, ::admitDetached)
                        admitDetached()
                        onSelectionReady()
                    }
                    if (directory != null) {
                        val progressChapter = selectedReadingProgress?.locator?.document?.contentId
                        if (selectedChapter == null) {
                            selectedChapter = progressChapter?.let { contentId -> directory.chapters.firstOrNull { it.chapterId == contentId } }
                        }
                    }
                    if (detail != null) {
                        adoptDetail(detail, lease, admission = ::admitDetached)
                    } else if (snapshot || directory != null && selectedChapter != null) {
                        admitDetached()
                        persistSelection(summary, lease, selectedChapter)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SourceException) {
                } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                } catch (_: StorageException) {
                } catch (_: java.io.IOException) {
                } catch (_: android.database.sqlite.SQLiteException) {
                }
            }
        } else {
            if (pending) {
                if (selectionRead != null) selectionRead.await() else hydrateSelection(summary, ::admit)
                admit()
                onSelectionReady()
            }
            if (directory != null) {
                val progressChapter = selectedReadingProgress?.locator?.document?.contentId
                if (selectedChapter == null) {
                    selectedChapter = progressChapter?.let { contentId -> directory.chapters.firstOrNull { it.chapterId == contentId } }
                }
            }
            if (detail != null) {
                if (entryScope != null) entryScope.launch {
                    try {
                        adoptDetail(detail, lease, admission = ::admitDetached)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: SourceException) {
                    } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                    } catch (_: StorageException) {
                    } catch (_: java.io.IOException) {
                    } catch (_: android.database.sqlite.SQLiteException) {
                    }
                }
                else adoptDetail(detail, lease, admission = ::admit)
            }
            else if (snapshot || directory != null && selectedChapter != null) {
                if (entryScope != null) entryScope.launch {
                    try {
                        admitDetached()
                        persistSelection(summary, lease, selectedChapter)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: SourceException) {
                    } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                    } catch (_: StorageException) {
                    } catch (_: java.io.IOException) {
                    } catch (_: android.database.sqlite.SQLiteException) {
                    }
                } else persistSelection(summary, lease, selectedChapter)
            }
        }
        admit()
        cachedDetail != null || directory != null
    }

    suspend fun prepareResume(identity: BookIdentity.Remote): Boolean {
        val entry = library.readerHistoryEntry(identity) ?: return false
        return prepareResume(entry)
    }

    suspend fun prepareResume(entry: LibraryEntry): Boolean {
        val load = prepareResumeLoad(entry, includeCatalog = true) ?: return false
        clearPreparedResumeLoad()
        preparedResumeLoad = PendingResume(PreparedResume(load))
        return true
    }

    internal suspend fun prepareResumeLoad(
        entry: LibraryEntry,
        includeCatalog: Boolean = false,
        routeCurrent: () -> Boolean = { true },
        preloaded: PreloadedResumeRead? = null,
    ): SourceReaderLoad? {
        val identity = entry.book.identity as? BookIdentity.Remote ?: return null
        val active = sessionOwner.active()
        val activePackage = active?.packageInfo?.takeIf { it.manifest.sourceId.value == identity.sourceId }
        if (activePackage?.sourcePolicy?.forum != null)
            return null
        val lease = captureSourceSessionLease(identity.sourceId)
        val authority = normalizedAuthority(identity.sourceId)
        val sourceOwner = readerSourceOwner(identity, lease)
        val imageOwner = readerImageOwner(identity, lease, sourceOwner)
        val retirement = modern.readRetirement
        val context = currentCoroutineContext()
        var expectedGeneration = selectionGeneration
        var expectedIdentity = selectedBook?.identity
        fun admit(checkRoute: Boolean = true) {
            context.ensureActive()
            if ((checkRoute && !routeCurrent()) || !hasCurrentCacheOwner(identity.sourceId, active, lease, authority) ||
                modern.readRetirement != retirement ||
                selectionGeneration != expectedGeneration || selectedBook?.identity != expectedIdentity)
                throw CancellationException("Reader cache restoration retired")
        }
        val restoredLocator = entry.progress?.locator
        if (restoredLocator != null && restoredLocator.document.book != identity) return null
        admit()
        val includeCatalogMeta = includeCatalog || entry.book.canonicalUrl == null
        val reusablePreload = preloaded?.takeIf {
            it.authority == authority &&
                it.savedId == restoredLocator?.document?.contentId &&
                (it.savedId == null || !hasPendingChapterWrite(identity to it.savedId))
        }
        // Reusing text does not grant or forbid live work: only an enabled, matching session does.
        val (cached, offlineOnly) = withContext(Dispatchers.IO) {
            coroutineScope {
                val enabled = if (lease == null || !entry.sourceAvailable || reusablePreload != null) null else async {
                    library.sourceRemotePolicy(identity.sourceId)?.sourceEnabled == true
                }
                val savedId = restoredLocator?.document?.contentId
                val bodyTask = if (savedId == null || reusablePreload != null) null else async {
                    flushPendingChapterWrite(identity to savedId)
                    normalizedStore.awaitDocumentWrites(identity, savedId, authority)
                    normalizedStore.readDocument(identity, savedId, authority)
                }
                val detailTask = if (!includeCatalogMeta) null else async {
                    normalizedStore.readDetailForRestore(identity, authority, activePackage?.packageSha256,
                        requirePackageRevision = activePackage?.sourcePolicy != null)
                }
                val directoryTask = async {
                    normalizedStore.readTimedDirectory(identity, authority)?.takeIf { it.value.bookIdentity == identity }
                }
                val body = if (reusablePreload != null) reusablePreload.document else bodyTask?.await()
                val isEnabled = if (reusablePreload != null && lease != null && entry.sourceAvailable) {
                    reusablePreload.sourceEnabled
                } else {
                    enabled?.await()
                }
                if (body == null && savedId != null && isEnabled == true) {
                    prewarmActiveRuntime(identity.sourceId)
                }
                val layoutTask = body?.let { doc -> launch { precomputeReaderLayoutItems(applicationContext, doc) } }
                val detail = detailTask?.await()
                val timedDirectory = if (body != null && !includeCatalog) {
                    directoryTask.cancel()
                    null
                } else {
                    directoryTask.await()
                }
                val chapterId = savedId ?: timedDirectory?.value?.chapters?.firstOrNull()?.chapterId ?: run {
                    layoutTask?.cancel()
                    return@coroutineScope null
                }
                val document = if (savedId == null) {
                    flushPendingChapterWrite(identity to chapterId)
                    normalizedStore.awaitDocumentWrites(identity, chapterId, authority)
                    normalizedStore.readDocument(identity, chapterId, authority)?.also { doc ->
                        precomputeReaderLayoutItems(applicationContext, doc)
                    }
                } else {
                    layoutTask?.join()
                    body
                }
                val offlineOnly = isEnabled != true
                if (document == null && (offlineOnly || savedId == null)) return@coroutineScope null
                val chapter = timedDirectory?.value?.chapters?.firstOrNull { it.chapterId == chapterId }
                    // This local identity is never passed to a source as a URL or proof of membership.
                    ?: SourceChapter(chapterId, document?.title?.takeIf { it.length in 1..512 } ?: chapterId, "")
                Triple(detail, timedDirectory, chapter to document) to offlineOnly
            }
        }?.also {
            admit(checkRoute = false)
        } ?: return null
        admit()
        val (detail, timedDirectory, chapterDocument) = cached
        val directory = timedDirectory?.value
        val (chapter, document) = chapterDocument
        val summary = detail?.currentDetail?.summary ?: detail?.summary ?: runCatching {
            SourceBookSummary(identity, entry.book.title, entry.book.author, entry.book.coverUrl,
                entry.book.canonicalUrl.orEmpty(), coverPurpose = entry.book.coverPurpose)
        }.getOrNull() ?: return null
        // The book and chapter form one selection under the already admitted cache lease.
        beginBookSelection(summary, lease)
        expectedIdentity = identity
        selectedReadingProgress = entry.progress
        progressKnown = true
        bindChapter(chapter)
        expectedGeneration = selectionGeneration
        admit()
        if (includeCatalog) persistSelection(summary, lease, chapter)
        else scheduleReaderSelection(summary, lease, chapter)
        admit()
        detailState = detail?.currentDetail?.let { SourceBookState.Content(it) } ?: SourceBookState.Loading
        detailFetchedAtEpochMillis = if (detail?.currentDetail != null) detail.fetchedAtEpochMillis else null
        if (directory != null) {
            directoryContentOwner = { sourceOwner() && (lease == null || hasCurrentSourceSession(lease)) }
            directoryState = SourceBookState.Content(directory)
            directoryFetchedAtEpochMillis = timedDirectory?.fetchedAtEpochMillis
        } else {
            directoryFetchedAtEpochMillis = null
        }
        return SourceReaderLoad(sourceOwner = sourceOwner, imageOwner = imageOwner, document = document,
            restoredLocator = restoredLocator, offlineOnly = offlineOnly)
    }

    /** Capture the whole target now; writes outlive the departing Detail composition, not the source owner. */
    internal fun beginReaderSelection(chapter: SourceChapter) {
        val book = requireNotNull(selectedBook)
        val lease = captureSourceSessionLease(book.identity.sourceId) ?: throw CancellationException("Reader selection retired")
        if (!hasCurrentSourceSession(lease) || readingHandoverGeneration == null ||
            SourceGatewayFactory.ownerGeneration(applicationContext, lease.active.packageInfo) != readingHandoverGeneration) {
            throw CancellationException("Reader selection retired")
        }
        selectChapter(chapter)
        scheduleReaderSelection(book, lease, chapter)
    }

    private fun scheduleReaderSelection(book: SourceBookSummary, lease: SourceSessionLease?, chapter: SourceChapter) {
        val generation = selectionGeneration
        val retirement = modern.readRetirement
        snapshotPending = true
        coalescerScope.launch(Dispatchers.Main.immediate) {
            if (matchesSelection(book, generation) && retirement == modern.readRetirement && selectedChapter == chapter) {
                persistSelection(book, lease, chapter)
            }
        }
    }

    suspend fun prepareChapter(chapter: SourceChapter) {
        selectChapter(chapter)
        saveChapterSelection(chapter)
    }

    internal suspend fun prepareLinkedChapter(chapter: SourceChapter, fragment: String,
        stillRequested: () -> Boolean, onReserved: () -> Unit): Boolean {
        val book = selectedBook ?: return false
        val lease = captureSourceSessionLease(book.identity.sourceId) ?: return false
        if (!hasCurrentSourceSession(lease) || readingHandoverGeneration == null ||
            SourceGatewayFactory.ownerGeneration(applicationContext, lease.active.packageInfo) != readingHandoverGeneration) return false
        val generation = ++selectionGeneration
        val id = "$navigationSession:$generation"
        onReserved()
        var published = false
        try {
            if (!persistSelection(book, lease, chapter, fragment, id)) return false
            currentCoroutineContext().ensureActive()
            if (!stillRequested() || !matchesSelection(book, generation) || !hasCurrentSourceSession(lease)) return false
            selectedChapter = chapter
            readerSelectionId = id
            verifiedChapterLoad = null
            clearPreparedResumeLoad()
            published = true
            return true
        } finally {
            if (!published && matchesSelection(book, generation) && !navigationSaveFailed) {
                // A commit can outlive a cancelled caller. Fence it and queue the retained origin.
                selectionGeneration++
                selectedChapter?.let { scheduleReaderSelection(book, lease, it) }
            }
        }
    }

    private fun selectChapter(chapter: SourceChapter) {
        selectionGeneration += 1
        bindChapter(chapter)
    }

    private fun bindChapter(chapter: SourceChapter) {
        readerSelectionId = "$navigationSession:$selectionGeneration"
        verifiedChapterLoad = null
        clearPreparedResumeLoad()
        selectedChapter = chapter
    }

    private suspend fun saveChapterSelection(chapter: SourceChapter) {
        val book = selectedBook ?: return
        val lease = captureSourceSessionLease(book.identity.sourceId)
        if (lease != null && (!hasCurrentSourceSession(lease) || readingHandoverGeneration == null ||
                SourceGatewayFactory.ownerGeneration(applicationContext, lease.active.packageInfo) != readingHandoverGeneration)) {
            throw CancellationException("Chapter selection retired")
        }
        persistSelection(book, lease, chapter)
    }

    /** Counts only readable normalized documents whose entire remote image set is present on disk. */
    internal suspend fun cachedChapterIds(identity: BookIdentity.Remote, chapterIds: Collection<String>,
        readbacks: OfflineMediaReadbacks? = null, visible: () -> Set<String> = { emptySet() },
        onProgress: suspend (Set<String>) -> Unit = {}): Set<String> {
        if (chapterIds.isEmpty()) return emptySet()
        val book = selectedBook?.takeIf { it.identity == identity } ?: return emptySet()
        val generation = selectionGeneration
        val lease = captureSourceSessionLease(identity.sourceId) ?: return emptySet()
        val authority = modern.normalizedAuthority(lease.active)
        val retirement = modern.readRetirement
        val media = readerMedia
        val context = currentCoroutineContext()
        fun admit() {
            context.ensureActive()
            if (!matchesSelection(book, generation) || !hasCurrentSourceSession(lease) ||
                modern.readRetirement != retirement || readerMedia != media ||
                modern.normalizedAuthority(lease.active) != authority)
                throw CancellationException("Chapter cache status owner retired")
        }
        val directory = (directoryState as? SourceBookState.Content)?.value?.takeIf { it.bookIdentity == identity }
        val selected = selectedChapter
        admit()
        if (lease.active.packageInfo.sourcePolicy?.forum != null) {
            return withForumCacheController(book, lease.active.packageInfo, media, ::admit, offlineOnly = true,
                readAdmission = {}, readbacks = readbacks) { engine ->
                val navigation = engine.state.navigation ?: return@withForumCacheController emptySet()
                val cachedPages = withContext(Dispatchers.IO) {
                    admit()
                    normalizedStore.forumPageCandidates(engine.state.lease,
                        navigation.catalogueEntries.mapTo(linkedSetOf()) { it.physicalPage })
                }
                admit()
                withContext(Dispatchers.IO) {
                    engine.cachedPhysicalContentIds(chapterIds, cachedPages, visible, onProgress, ::admit)
                }
            } ?: emptySet()
        }
        val cached = withContext(Dispatchers.IO) {
            admit()
            for ((key, pending) in pendingChapterWrites) {
                if (key.first == identity && key.second in chapterIds) {
                    pending.join()
                }
            }
            normalizedStore.awaitBookDocumentWrites(identity)
            admit()
            val chapters = (directory ?: normalizedStore.readDirectory(identity, authority))?.chapters.orEmpty()
                .associateBy(SourceChapter::chapterId)
            val docCandidates = normalizedStore.cachedDocumentIds(identity, chapterIds, authority)
            val candidateSet = docCandidates.toHashSet()
            val initialVisible = visible().filterTo(linkedSetOf()) { it in candidateSet }
            var visibleEmitted = false
            var lastEmittedSize = 0
            val result = linkedSetOf<String>()
            for (chapterId in prioritizedChapterIds(docCandidates, visible)) {
                initialVisible.remove(chapterId)
                admit()
                val document = normalizedStore.readDocument(identity, chapterId, authority) ?: continue
                admit()
                val images = readerRemoteImages(document)
                val complete = if (images.isEmpty()) true else {
                    val chapter = chapters[chapterId] ?: selected?.takeIf { it.chapterId == chapterId } ?: continue
                    try {
                        requireReaderMedia(lease, media)
                        val requests = images.map { image -> sourceReaderImageRequest(image, document, chapter,
                            requireNotNull(media?.packageRevision), requireNotNull(media?.credentialRevision), admission = ::admit) }
                        val repository = requireNotNull(media?.repository)
                        requests.all { request -> repository.verifyOffline(request, readbacks, ::admit) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                }
                admit()
                if (complete) result += chapterId
                if (result.size > lastEmittedSize &&
                    ((initialVisible.isEmpty() && !visibleEmitted) || result.size - lastEmittedSize >= 8)) {
                    visibleEmitted = true
                    lastEmittedSize = result.size
                    admit()
                    onProgress(result.toSet())
                }
            }
            result
        }
        admit()
        return cached
    }

    private fun readerRemoteImages(document: ReaderDocument): List<ReaderBlock.Image> = document.blocks.asSequence()
        .flatMap { it.nestedBlocks().asSequence() }
        .filterIsInstance<ReaderBlock.Image>()
        .filter { it.resource is ReaderResourceRef.RemoteHttps }
        .distinctBy { it.resource }
        .toList()

    private fun requireReaderMedia(lease: SourceSessionLease, media: SourceCoverCacheState?) {
        require(media?.repository != null && media.sourceId == lease.active.packageInfo.manifest.sourceId.value &&
            media.packageRevision == lease.active.packageInfo.packageSha256 && !media.credentialRevision.isNullOrBlank()) {
            "reader-resource-cache-unavailable"
        }
        if (lease.active.packageInfo.sourcePolicy != null) {
            require(media.credentialRevision == SourceGatewayFactory.durableOwner(applicationContext, lease.active.packageInfo)) {
                "reader-resource-credential-partition-mismatch"
            }
        }
    }

    /** Manual download succeeds only after the full exact resource batch and normalized document read back. */
    internal suspend fun cacheChapter(book: SourceBookSummary, chapter: SourceChapter,
        completedMedia: OfflineMediaReadbacks? = null, redownload: Boolean = false,
        directory: SourceDirectory? = null, batchRevision: Long? = null,
        target: OfflineMediaTarget = OfflineMediaTarget()): ChapterCacheResult = target.track(normalizedStore::mediaClaims) {
        downloadChapter(book, chapter, completedMedia, redownload, directory, batchRevision, target)
    }

    private suspend fun downloadChapter(book: SourceBookSummary, chapter: SourceChapter,
        completedMedia: OfflineMediaReadbacks?, redownload: Boolean, directory: SourceDirectory?,
        batchRevision: Long?, target: OfflineMediaTarget): ChapterCacheResult {
        val generation = selectionGeneration
        if (redownload && directory == null) return ChapterCacheResult.FAILED
        if (directory != null && (directory.bookIdentity != book.identity || chapter !in directory.chapters))
            return ChapterCacheResult.CANCELLED
        if (!matchesSelection(book, generation)) return ChapterCacheResult.CANCELLED
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return ChapterCacheResult.FAILED
        if (batchRevision != null && batchRevision != lease.sourceEnabledRevision) return ChapterCacheResult.CANCELLED
        if (directory != null && !directory.supportsDetailCache(lease.active.packageInfo.sourcePolicy?.forum != null))
            return ChapterCacheResult.FAILED
        val authority = modern.normalizedAuthority(lease.active)
        val retirement = modern.readRetirement
        val media = readerMedia
        val context = currentCoroutineContext()
        fun admitSelection() {
            context.ensureActive()
            if (!matchesSelection(book, generation) || modern.readRetirement != retirement || readerMedia != media ||
                directory != null && (directoryState as? SourceBookState.Content)?.value !== directory)
                throw CancellationException("Chapter download owner retired")
        }
        fun admitLocal() {
            admitSelection()
            if (!hasCurrentSourceSessionMemory(lease)) throw CancellationException("Chapter download owner retired")
        }
        fun admit() {
            admitSelection()
            if (!hasCurrentCacheOwner(book.identity.sourceId, lease.active, lease, authority))
                throw CancellationException("Chapter download credentials retired")
        }
        suspend fun commit(action: () -> Unit) {
            SourceGatewayFactory.withSourcePublication(applicationContext) {
                admit()
                library.withSourceEnabledRevision(book.identity.sourceId, requireNotNull(lease.sourceEnabledRevision)) {
                    withContext(Dispatchers.Main.immediate) {
                        SourceGatewayFactory.withSourceCredentialPublication(applicationContext) {
                            admit()
                            if (!performWithCurrentSourceSession(lease, action))
                                throw CancellationException("Chapter download owner retired")
                        }
                    }
                }
            }
        }
        suspend fun commitMedia(action: suspend () -> Unit) {
            SourceGatewayFactory.withSourcePublication(applicationContext) {
                admit()
                library.withSourceEnabledRevision(book.identity.sourceId, requireNotNull(lease.sourceEnabledRevision)) {
                    withContext(Dispatchers.Main.immediate) { admitLocal(); action() }
                }
            }
        }
        return try {
            admit()
            admitSourceRead(lease)
            if (lease.active.packageInfo.sourcePolicy?.forum != null) {
                val complete = withSourceReadRefresh(redownload) {
                    withForumCacheController(book, lease.active.packageInfo, media, ::admit, offlineOnly = false,
                        readAdmission = { admitSourceRead(lease) }, readbacks = completedMedia, replace = redownload) { engine ->
                        val entry = forumEntrySelection(engine.state, chapter.chapterId)
                        engine.cachePhysical(entry.entryId)
                    }
                } == true
                admit()
                admitSourceRead(lease)
                return if (complete) ChapterCacheResult.CACHED else ChapterCacheResult.FAILED
            }
            flushPendingChapterWrite(book.identity to chapter.chapterId)
            admit()
            val packageInfo = lease.active.packageInfo
            val acquisition = NormalizedSourceStore.ChapterAcquisition(packageInfo.packageSha256, chapter)
            val epoch = normalizedStore.captureExplicitWriteEpoch(book.identity, chapter.chapterId, authority)
            val retained = withContext(Dispatchers.IO) {
                normalizedStore.awaitDocumentWrites(book.identity, chapter.chapterId, authority)
                if (redownload) null else normalizedStore.readAcquiredDocument(book.identity, authority, acquisition)
            }
            admit()
            var directoryAdmitted = false
            suspend fun admitChapterNetwork() {
                admitSourceRead(lease)
                if (!directoryAdmitted && packageInfo.sourcePolicy != null) {
                    modern.ensureNativeChapter(book.identity, chapter)
                    admit()
                    directoryAdmitted = true
                }
            }
            val document = retained?.document ?: withSourceReadRefresh(redownload) {
                admitChapterNetwork()
                lease.client.chapter(chapter, book.identity.remoteBookId, offlineOnly = false, admission = { admitSourceRead(lease); admit() })
                    .also { admitSourceRead(lease); admit() }
            }
            if (document.identity.book != book.identity || document.identity.contentId != chapter.chapterId)
                return ChapterCacheResult.FAILED
            val images = readerRemoteImages(document)
            val requests = if (images.isEmpty()) emptyList() else {
                requireReaderMedia(lease, media)
                images.map { image -> sourceReaderImageRequest(image, document, chapter,
                    requireNotNull(media?.packageRevision), requireNotNull(media?.credentialRevision),
                    networkAdmission = {
                        if ((image.resource as ReaderResourceRef.RemoteHttps).purpose == MediaPurpose.PUBLIC) admitSourceRead(lease)
                        else admitChapterNetwork()
                    }, admission = ::admitLocal) }
            }
            val readbacks = requests.map { request ->
                admit()
                admitSourceRead(lease)
                val readback = requireNotNull(media?.repository).cacheForOffline(request, ::commitMedia)
                admit()
                admitSourceRead(lease)
                readback
            }
            admit()
            admitSourceRead(lease)
            suspend fun verifyMedia(): Boolean = readbacks.all { readback ->
                admit()
                readback.verify(completedMedia, ::admit).also { admit() }
            }
            val persisted = withContext(Dispatchers.IO) {
                admit()
                if (retained != null) {
                    normalizedStore.markExplicitDownloadAndVerify(book.identity, chapter.chapterId, authority, target, ::commit) {
                        normalizedStore.isCurrent(epoch) && retained.verifyReadback() && verifyMedia()
                    }
                } else {
                    normalizedStore.writeAndVerifyDocument(book.identity, chapter.chapterId, document, authority,
                        acquisition, epoch, ::verifyMedia, ::commit)
                }
            }
            if (persisted) ChapterCacheResult.CACHED else ChapterCacheResult.FAILED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            admit()
            when {
                target.accepted -> ChapterCacheResult.CACHED
                batchRevision != null && sourceEnabledRevision(book.identity.sourceId) != batchRevision -> ChapterCacheResult.CANCELLED
                else -> ChapterCacheResult.FAILED
            }
        }
    }

    /** Cache work captures a private controller, but never mounts a renderer or writes a visit. */
    private suspend fun <T> withForumCacheController(
        book: SourceBookSummary, packageInfo: VerifiedHxpPackage, media: SourceCoverCacheState?,
        admit: () -> Unit, offlineOnly: Boolean, readAdmission: suspend () -> Unit,
        readbacks: OfflineMediaReadbacks? = null, replace: Boolean = false,
        action: suspend (ForumReaderController) -> T,
    ): T? {
        admit()
        val source = nativeProjection {
            captureForumSource(packageInfo, book.identity, readAdmission = readAdmission) {
                runCatching { admit() }.isSuccess
            }
        }
        var engine: ForumReaderController? = null
        try {
            val retained = forumStore(source, media ?: return null, book.canonicalUrl, readbacks)
            val cachedLease = if (replace) null else retained.readInitialLease()
            val saved = if (!offlineOnly && cachedLease != null) retained.reusablePage(cachedLease, 1) else null
            val store = if (offlineOnly) retained else retained.replacement(replace, saved)
            val initialOperation = if (offlineOnly) null else source.captureOperation().also { it.admitNetwork() }
            val fetched = if (initialOperation == null || saved != null) null else source.load(
                ForumPageTarget.PhysicalPage(1), false, source.limits.deadlineMillis, initialOperation)
            admit()
            val forumLease = fetched?.let(source::lease) ?: cachedLease ?: return null
            val initial = if (!replace && fetched != null && cachedLease == null)
                retained.reusablePage(forumLease, 1) ?: fetched else saved ?: fetched
            val controller = ForumReaderController(forumLease, source, store, {})
            engine = controller
            if (initial != null) controller.loadInitial(initial, requireNotNull(initialOperation), refresh = replace)
            else controller.loadPhysical(physicalPage = 1, offlineOnly = true)
            admit()
            if (controller.state.failure != null || controller.state.storyBoundary == null || controller.state.rootOnly) return null
            val result = action(controller)
            admit()
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SourceException) {
            admit()
            return null
        } catch (_: ForumEvidenceException) {
            admit()
            return null
        } finally {
            engine?.close()
            source.close()
        }
    }

    suspend fun requestChapter(
        book: SourceBookSummary = requireNotNull(selectedBook) { "Book is not selected" },
        chapter: SourceChapter = requireNotNull(selectedChapter) { "Chapter is not selected" },
        offlineOnly: Boolean = false,
        prefetchedLoad: SourceReaderLoad? = null,
        refresh: Boolean = false,
        restoreProgress: Boolean = true,
        cacheChecked: Boolean = false,
        deferPersistToPublish: Boolean = false,
        awaitPrefetch: (suspend () -> SourceReaderLoad)? = null,
    ): SourceReaderLoad = SourceReadTrace.operation(SourceReadTrace.Operation.CHAPTER) {
        SourceReadTrace.read(SourceReadTrace.Operation.CHAPTER) {
            requestChapterBody(book, chapter, offlineOnly, prefetchedLoad, refresh, restoreProgress, cacheChecked,
                deferPersistToPublish, awaitPrefetch)
        }
    }

    private suspend fun requestChapterBody(
        book: SourceBookSummary,
        chapter: SourceChapter,
        offlineOnly: Boolean,
        prefetchedLoad: SourceReaderLoad?,
        refresh: Boolean,
        restoreProgress: Boolean,
        cacheChecked: Boolean,
        deferPersistToPublish: Boolean,
        awaitPrefetch: (suspend () -> SourceReaderLoad)?,
    ): SourceReaderLoad {
        val generation = selectionGeneration
        suspend fun restoredLocator(): ReaderLocator? = if (!restoreProgress) null else
            library.progress(book.identity)?.locator?.takeIf { it.document.contentId == chapter.chapterId }
        if (!refresh && !offlineOnly && (awaitPrefetch != null || prefetchedLoad?.publication != null)) {
            // This request owns selection, not the acquisition. Do not capture a replacement lease.
            val restored: ReaderLocator?
            val outcome = if (awaitPrefetch != null) {
                restored = restoredLocator()
                SourceReadTrace.current()?.begin(SourceReadTrace.Stage.PREFETCH_HANDOFF)
                awaitPrefetch()
            } else {
                val prepared = requireNotNull(prefetchedLoad)
                val (locator, disabled) = if (restoreProgress) {
                    val loc = if (progressKnown && selectedBook?.identity == book.identity) {
                        selectedReadingProgress?.locator?.takeIf { it.document.contentId == chapter.chapterId }
                    } else {
                        withContext(Dispatchers.IO) { restoredLocator() }
                    }
                    loc to (library.sourceRemotePolicy(book.identity.sourceId)?.sourceEnabled == false)
                } else {
                    null to (library.sourceRemotePolicy(book.identity.sourceId)?.sourceEnabled == false)
                }
                restored = locator
                currentCoroutineContext().ensureActive()
                if (!matchesSelection(book, generation) || !prepared.sourceOwner())
                    throw CancellationException("Reader request retired")
                if (disabled) return SourceReaderLoad(sourceOwner = prepared.sourceOwner, imageOwner = prepared.imageOwner,
                    failure = sourceDisabled(), restoredLocator = restored)
                prepared
            }
            currentCoroutineContext().ensureActive()
            if (!matchesSelection(book, generation) || outcome.offlineOnly || outcome.publication == null ||
                !outcome.sourceOwner() || (awaitPrefetch == null && outcome.failure != null) ||
                (outcome.failure == null && outcome.document?.identity?.let {
                    it.book == book.identity && it.contentId == chapter.chapterId
                } != true)) throw CancellationException("Reader prefetch owner retired")
            SourceReadTrace.current()?.pass(if (awaitPrefetch == null) SourceReadTrace.Stage.CHAPTER_MEMORY_HIT
                else SourceReadTrace.Stage.PREFETCH_HANDOFF)
            if (!deferPersistToPublish && outcome.failure == null && outcome.document != null) outcome.persistOnConsume?.invoke()
            return if (restored == outcome.restoredLocator) outcome else outcome.copy(restoredLocator = restored)
        }
        val captured = if (offlineOnly) captureSourceSessionLease(book.identity.sourceId)
            else captureSourceNetworkLease(book.identity.sourceId)
        val authority = normalizedAuthority(book.identity.sourceId)
        val active = sessionOwner.active()
        val retirement = modern.readRetirement
        val context = currentCoroutineContext()
        fun admit() {
            context.ensureActive()
            if (!matchesSelection(book, generation) || !hasCurrentCacheOwner(book.identity.sourceId, active, captured, authority) ||
                modern.readRetirement != retirement)
                throw sessionSupersededException()
        }
        val sourceOwner = readerSourceOwner(book.identity, captured)
        val imageOwner = readerImageOwner(book.identity, captured, sourceOwner)
        val lease = if (offlineOnly) null else (captured
            ?: return SourceReaderLoad(sourceOwner = sourceOwner, imageOwner = imageOwner, failure = sourceNotOpenException()))
        var restored: ReaderLocator? = null
        return try {
            admit()
            lease?.let { admitSourceRead(it) }
            restored = restoredLocator()
            admit()
            val exactPrefetch = prefetchedLoad.takeUnless { refresh || offlineOnly }
            if (exactPrefetch != null) {
                val document = exactPrefetch.document
                if (exactPrefetch.offlineOnly || document == null || document.identity.book != book.identity ||
                    document.identity.contentId != chapter.chapterId || !exactPrefetch.sourceOwner()) {
                    throw CancellationException("Reader prefetch owner retired")
                }
                SourceReadTrace.current()?.pass(SourceReadTrace.Stage.CHAPTER_MEMORY_HIT)
                if (!deferPersistToPublish) exactPrefetch.persistOnConsume?.invoke()
            }
            var deferredPersist: (() -> Unit)? = exactPrefetch?.persistOnConsume.takeIf { deferPersistToPublish }
            val document = exactPrefetch?.document ?: loadDocument(
                book = book,
                chapter = chapter,
                offlineOnly = offlineOnly,
                lease = lease,
                authority = authority,
                admission = ::admit,
                refresh = refresh,
                cacheChecked = cacheChecked,
                deferPersistAction = if (deferPersistToPublish) { action -> deferredPersist = action } else null,
            )
            admit()
            lease?.let { admitSourceRead(it) }
            SourceReaderLoad(sourceOwner = exactPrefetch?.sourceOwner ?: sourceOwner,
                imageOwner = exactPrefetch?.imageOwner ?: imageOwner, document = document,
                restoredLocator = restored, offlineOnly = offlineOnly,
                publication = exactPrefetch?.publication ?: captured?.let(::readerPublication),
                persistOnConsume = deferredPersist)
        } catch (error: SourceException) {
            SourceReaderLoad(sourceOwner = sourceOwner, imageOwner = imageOwner, failure = error, restoredLocator = restored)
        }
    }

    /**
     * Resolves one adjacent chapter for the active Reader session without changing foreground
     * selection or persisting an explicit offline/downloaded chapter. A failure belongs only to a
     * foreground selection that claimed this exact acquisition before it finished.
     */
    internal suspend fun prefetchChapter(
        book: SourceBookSummary,
        chapter: SourceChapter,
        sourceOwner: () -> Boolean,
    ): SourceReaderLoad? = prefetchChapter(book, chapter, selectionOwner = null, onAdmitted = null, sourceOwner = sourceOwner)

    internal suspend fun prefetchChapter(
        book: SourceBookSummary,
        chapter: SourceChapter,
        selectionOwner: (() -> Boolean)?,
        onAdmitted: ((suspend () -> Unit) -> Unit)?,
        onSubmitted: () -> Unit = {},
        sourceOwner: () -> Boolean,
    ): SourceReaderLoad? {
        val generation = selectionGeneration
        val context = currentCoroutineContext()
        context.ensureActive()
        fun selectionCurrent() = selectionOwner?.invoke() ?: matchesSelection(book, generation)
        if (!selectionCurrent() || !sourceOwner()) return null
        val lease = captureSourceNetworkLease(book.identity.sourceId) ?: return null
        val authority = normalizedAuthority(book.identity.sourceId)
        val active = sessionOwner.active()
        val retirement = modern.readRetirement
        val resultOwner = readerSourceOwner(book.identity, lease)
        fun current() = selectionCurrent() && sourceOwner() &&
            hasCurrentCacheOwner(book.identity.sourceId, active, lease, authority) && modern.readRetirement == retirement
        fun admitSelection() {
            context.ensureActive()
            if (!current()) throw CancellationException("Reader prefetch retired")
        }
        suspend fun requireLease() {
            try {
                admitSourceEnabled(lease)
            } catch (error: SourceException) {
                throw CancellationException("Reader prefetch authority retired", error)
            }
            // A foreground claimant can outlive the completed preload job.
            currentCoroutineContext().ensureActive()
            if (!current()) throw CancellationException("Reader prefetch retired")
        }
        admitSelection()
        try {
            admitSourceEnabled(lease)
        } catch (_: SourceException) {
            return null
        }
        admitSelection()
        onAdmitted?.invoke(::requireLease)
        var failure: SourceException? = null
        var writeEpoch: NormalizedSourceStore.ExpectedExplicitWriteEpoch? = null
        val document = try {
            flushPendingChapterWrite(book.identity to chapter.chapterId)
            admitSelection()
            val cached = withContext(Dispatchers.IO) {
                normalizedStore.awaitDocumentWrites(book.identity, chapter.chapterId, authority)
                normalizedStore.readDocument(book.identity, chapter.chapterId, authority)
            }
            admitSelection()
            if (cached != null) onSubmitted()
            (cached ?: withContext(Dispatchers.IO) {
                requireLease()
                writeEpoch = normalizedStore.captureExplicitWriteEpoch(book.identity, chapter.chapterId, authority)
                if (lease.active.packageInfo.sourcePolicy != null) modern.ensureNativeChapter(book.identity, chapter)
                admitSelection()
                lease.client.chapter(chapter, book.identity.remoteBookId, offlineOnly = false,
                    admission = ::requireLease, onSubmitted = onSubmitted)
            }).also {
                if (it.identity.book != book.identity || it.identity.contentId != chapter.chapterId) throw wrongChapterIdentity()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onSubmitted() // Terminal preparation failure: no body can now be submitted.
            failure = error as? SourceException ?: SourceException(SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
                SourceDiagnostic("chapter-prefetch-failure", "chapter-prefetch", "acquisition-failed"))
            null
        }
        // Retirement is not a source failure and never starts a replacement read.
        if (onAdmitted != null) requireLease() else {
            try {
                admitSourceEnabled(lease)
            } catch (_: SourceException) {
                return null
            }
            admitSelection()
        }
        if (failure != null && onAdmitted == null) return null
        val fence = writeEpoch
        val once = AtomicBoolean(false)
        val persistAction: (() -> Unit)? = if (fence != null && document != null) {
            {
                if (once.compareAndSet(false, true)) {
                    persistInteractiveDocument(lease, book, chapter, document, authority, fence)
                }
            }
        } else null
        return SourceReaderLoad(sourceOwner = resultOwner, imageOwner = readerImageOwner(book.identity, lease, resultOwner),
            document = document, failure = failure, publication = readerPublication(lease),
            persistOnConsume = persistAction)
    }

    /**
     * Records only a Reader document that the mounted Reader has admitted. Browsing, Detail,
     * prefetch, and source caches never call this boundary.
     */
    suspend fun recordReaderVisit(identity: BookIdentity, visitedAt: Instant = Instant.now()): Boolean {
        val book = selectedBook?.takeIf { it.identity == identity } ?: return false
        library.commitShelfWrite({
            val existing = library.book(identity)
            val merged = mergeLibraryBook(existing, book, visitedAt)
            if (merged != existing) library.saveBook(merged)
            library.recordReaderVisit(identity, visitedAt)
            existing != null && merged != existing
        }) { metadataChanged ->
            if (metadataChanged) remoteLibrary.shelfChanged(identity, ShelfChange.Metadata)
            remoteLibrary.shelfChanged(identity, ShelfChange.Reader(visitedAt, null))
        }
        return true
    }

    suspend fun reloadDetail(offlineOnly: Boolean) {
        val book = selectedBook ?: return
        val generation = selectionGeneration
        val result = requestDetail(book, offlineOnly, refreshMetadata = true)
        if (matchesSelection(book, generation) && (result is SourceBookState.Content || detailState !is SourceBookState.Content)) detailState = result
    }

    suspend fun setSelectedRating(rating: Int?) {
        val book = requireNotNull(selectedBook) { "Book is not selected" }
        check(remoteLibrary.selectedLibraryEntry?.localMembership == true) { "Book is not in library" }
        library.commitShelfWrite({ library.setRating(book.identity, rating) }) {
            remoteLibrary.shelfChanged(book.identity, ShelfChange.Metadata)
        }
        remoteLibrary.refreshSelection(book)
    }

    suspend fun addSelectedLocalTag(detail: SourceBookDetail, tag: String) {
        val book = requireNotNull(selectedBook) { "Book is not selected" }
        check(detail.summary.identity == book.identity) { "Book detail is not available for local tags" }
        library.commitShelfWrite({
            val entry = library.libraryEntry(book.identity)
            if (entry == null) {
                library.ensureRetainedLibraryEntry(mergeLibraryBook(library.book(book.identity), detail.summary,
                    Instant.now(), detailAuthoritative = true, sourceTags = detail.tags))
            }
            library.setLocalTags(book.identity, entry?.localTags.orEmpty() + tag)
        }) { remoteLibrary.shelfChanged(book.identity, ShelfChange.Metadata) }
        remoteLibrary.refreshSelection(detail.summary)
    }

    suspend fun setSelectedReadLater(book: SourceBookSummary, enabled: Boolean, current: () -> Boolean) {
        val generation = selectionGeneration
        remoteLibrary.setReadLater(book, enabled) { current() && matchesSelection(book, generation) }
    }

    fun observeBookmarks(identity: BookIdentity): Flow<List<ReaderLocator>> =
        library.observeBookmarks(identity)

    suspend fun bookmarks(identity: BookIdentity): List<ReaderLocator> = library.bookmarks(identity)


    suspend fun removeBookmark(locator: ReaderLocator): Boolean {
        if (selectedBook?.identity != locator.document.book) return false
        return library.removeBookmark(locator)
    }

    suspend fun toggleBookmark(locator: ReaderLocator): Boolean {
        val identity = locator.document.book
        val summary = selectedBook?.takeIf { it.identity == identity }
            ?: return false
        if (library.book(identity) == null) {
            library.saveBook(mergeLibraryBook(existing = null, summary = summary, updatedAt = Instant.now()))
        }
        return library.toggleBookmark(locator)
    }


    suspend fun saveProgress(locator: ReaderLocator, precision: LocatorPrecision, firstVisit: Boolean = false,
        admission: (() -> Unit)? = null) {
        val book = selectedBook ?: return
        if (book.identity != locator.document.book) return
        val generation = selectionGeneration
        val progress = ReadingProgress(book.identity, locator)
        val result = observationWrites.withLock {
            commitMountedProgress(book, progress, firstVisit,
                preserveExact = firstVisit && precision != LocatorPrecision.EXACT &&
                    selectedReadingProgress?.locator?.document?.namesSameDocumentAs(locator.document) == true) {
                if (admission != null) admission()
                else if (selectionGeneration != generation) throw CancellationException("Reading selection retired")
            }
        }
        if (result == ProgressWriteResult.APPLIED && selectionGeneration == generation && selectedBook?.identity == book.identity) {
            if (admission == null && selectedChapter?.chapterId != locator.document.contentId) syncSelectedChapter(locator.document.contentId)
            selectedReadingProgress = progress
            progressKnown = true
        }
    }

    private suspend fun commitMountedProgress(book: SourceBookSummary, progress: ReadingProgress,
        firstVisit: Boolean, preserveExact: Boolean, admission: () -> Unit): ProgressWriteResult {
        val at = Instant.now()
        var metadataChanged = false
        return commitAdmittedShelfWrite({ checkActive ->
            library.saveMountedReaderProgress(progress, at.takeIf { firstVisit }, preserveExact,
                bookMetadata = { existing ->
                    // Page turns own a locator, not a catalog revision. Only admission can merge the summary.
                    if (!firstVisit && existing != null) existing else mergeLibraryBook(existing, book, at).also {
                        metadataChanged = existing != null && it != existing
                    }
                }, admission = { admission(); checkActive() })
        }) { result ->
            if (metadataChanged) remoteLibrary.shelfChanged(book.identity, ShelfChange.Metadata)
            if (firstVisit || result == ProgressWriteResult.APPLIED) {
                remoteLibrary.shelfChanged(book.identity, ShelfChange.Reader(at.takeIf { firstVisit },
                    progress.takeIf { result == ProgressWriteResult.APPLIED }))
            }
        }
    }

    suspend fun markChapterCompleted(
        identity: BookIdentity,
        chapterId: String,
        completedAt: Instant = Instant.now(),
        write: ReaderWrite? = captureReaderWrite(identity),
    ) {
        if (write == null || write.book.identity != identity || chapterId.isBlank()) return
        val consumer = readerStorageFeedback
        SourceGatewayFactory.withSourcePublication(applicationContext) {
            write.beforeSave()
            library.markChapterCompleted(identity, chapterId, completedAt,
                bookMetadata = { mergeLibraryBook(null, write.book, completedAt) }, admission = write::admit)
        }
        if (write.forSelection()) {
            val refreshed = withReaderStorageFeedback(committed = true, consumer = consumer) {
                val completed = library.completedChapterIds(identity)
                if (write.forSelection()) completedChapterIds = completed
            }
            if (!refreshed && write.forSelection()) completedChaptersKnown = false
        }
    }

    private suspend fun adoptDetail(detail: SourceBookDetail, lease: SourceSessionLease?,
        onAdmitted: (SourceBookDetail) -> Unit = {}, admission: () -> Unit) {
        val summary = detail.summary
        if (selectedBook?.identity != summary.identity) return
        suspend fun admit() {
            admission()
            lease?.let { if (it.sourceEnabledRevision == null) requireCurrentSourceSession(it) else admitSourceRead(it) }
        }
        admit()
        detailContentOwner = operationPackage?.let(::controlledBrowserOwner)
        val summaryChanged = selectedBook != summary
        selectedBook = summary
        readingHandoverGeneration = lease?.let { SourceGatewayFactory.ownerGeneration(applicationContext, it.active.packageInfo) } ?: readingHandoverGeneration
        onAdmitted(detail)
        home.adoptCover(summary)
        modern.adoptCover(summary)
        val homePartition = homeCachePartition
        if (lease != null && homePartition != null && homePartition.sourceId == summary.identity.sourceId &&
            homePartition.packageRevision == lease.active.packageInfo.packageSha256 && lease.active.packageInfo.sourcePolicy == null) {
            admit()
            writeNormalized(lease) { commit ->
                normalizedStore.persistBookCoverUrl(summary, homePartition.packageRevision, homePartition.credentialRevision) { replace ->
                    commit {
                        admission()
                        if (homeCachePartition == homePartition) replace()
                    }
                }
            }
        }
        admit()
        if (snapshotPending || summaryChanged || selectedChapter != null) persistSelection(summary, lease, selectedChapter)
        admit()
        val changed = persistCatalogDetail(detail, authoritative = true, admission = ::admit)
        if (changed && selectedBook?.identity == summary.identity) {
            remoteLibrary.refreshSelection(summary)
            admit()
        }
    }

    private suspend fun persistCatalogDetail(detail: SourceBookDetail, authoritative: Boolean, admission: suspend () -> Unit): Boolean {
        val summary = detail.summary
        admission()
        val existing = library.book(summary.identity)
        admission()
        if (existing != null) {
            val merged = mergeLibraryBook(
                existing = existing,
                summary = summary,
                updatedAt = Instant.now(),
                detailAuthoritative = authoritative,
                sourceTags = detail.tags.takeIf { authoritative },
            )
            if (merged != existing) {
                SourceGatewayFactory.withSourcePublication(applicationContext) {
                    commitAdmittedShelfWrite({ checkActive ->
                        library.saveBook(merged) { admission(); checkActive() }
                    }) {
                        if (existing.title != merged.title || existing.author != merged.author || existing.coverUrl != merged.coverUrl ||
                            existing.coverPurpose != merged.coverPurpose || existing.canonicalUrl != merged.canonicalUrl) {
                            remoteLibrary.invalidateFolderDisplay()
                        }
                        remoteLibrary.shelfChanged(summary.identity, ShelfChange.Metadata)
                    }
                }
                admission()
                return true
            }
        }
        return false
    }

    private fun mergeLibraryBook(
        existing: LibraryBook?,
        summary: SourceBookSummary,
        updatedAt: Instant,
        detailAuthoritative: Boolean = false,
        sourceTags: Collection<String>? = null,
    ): LibraryBook {
        val base = existing ?: LibraryBook(
            identity = summary.identity,
            title = summary.title,
            author = summary.author,
            coverUrl = summary.coverUrl,
            coverPurpose = summary.coverPurpose,
            canonicalUrl = summary.canonicalUrl,
            addedAt = updatedAt,
            metadataUpdatedAt = updatedAt,
        )
        val summaryAuthor = summary.author
        val authors = when {
            detailAuthoritative -> summaryAuthor?.let(::setOf).orEmpty()
            summaryAuthor == null -> base.authors
            base.authors.isEmpty() || base.authors == setOf(base.author) -> setOf(summaryAuthor)
            else -> base.authors
        }
        val author = when {
            detailAuthoritative -> summaryAuthor
            summaryAuthor != null && summaryAuthor in authors -> summaryAuthor
            else -> base.author?.takeIf { it in authors } ?: authors.firstOrNull()
        }
        val merged = base.copy(
            title = summary.title,
            author = author,
            authors = authors,
            coverUrl = summary.coverUrl ?: base.coverUrl,
            coverPurpose = if (summary.coverUrl != null) summary.coverPurpose else base.coverPurpose,
            canonicalUrl = summary.canonicalUrl.takeIf(String::isNotBlank) ?: base.canonicalUrl,
            remoteTags = sourceTags?.toSet() ?: base.remoteTags,
        )
        return if (merged == base) base else merged.copy(metadataUpdatedAt = updatedAt)
    }

    private fun coalescedOwnerGeneration(lease: SourceSessionLease, pkg: VerifiedHxpPackage): String {
        val handover = SourceGatewayFactory.ownerGeneration(applicationContext, pkg) ?: "unverified"
        val credentialRevision = runCatching {
            SourceGatewayFactory.credentialStorageRevision(applicationContext, pkg)
        }.getOrDefault("")
        return "$handover\u0000${lease.active.ownerGeneration}\u0000${pkg.packageSha256}\u0000${lease.sourceEnabledRevision}\u0000$credentialRevision"
    }

    private suspend fun loadDetail(
        book: SourceBookSummary,
        offlineOnly: Boolean,
        lease: SourceSessionLease?,
        refreshMetadata: Boolean = false,
        admission: () -> Unit = {},
        useRetainedDetail: ((SourceBookDetail) -> Boolean)? = null,
        cacheChecked: Boolean = false,
    ): SourceBookDetail {
        admission()
        val effectiveOffline = offlineOnly || !isOnlineCheck()
        var staleCachePresent = false
        if (effectiveOffline || !refreshMetadata && !cacheChecked) {
            val active = sessionOwner.active()
            val authority = normalizedAuthority(book.identity.sourceId)
            val activePackage = if (effectiveOffline || library.sourceRemotePolicy(book.identity.sourceId)?.sourceEnabled == false) null else
                active?.packageInfo?.takeIf { it.manifest.sourceId.value == book.identity.sourceId }
            val cached = withContext(Dispatchers.IO) {
                normalizedStore.readTimedDetail(
                    identity = book.identity,
                    authority = authority,
                    expectedPackageRevision = activePackage?.packageSha256,
                    requirePackageRevision = activePackage?.sourcePolicy != null,
                    requireExplicitCoverPurpose = useRetainedDetail != null,
                )
            }
            currentCoroutineContext().ensureActive()
            admission()
            if (sessionOwner.active() != active || normalizedAuthority(book.identity.sourceId) != authority) throw sessionSupersededException()
            lease?.let { admitSourceRead(it) }
            if (cached != null) {
                if (cached.value.summary.identity != book.identity) throw wrongDetailIdentity()
                val decision = evaluateFreshness(
                    fetchedAtEpochMillis = cached.fetchedAtEpochMillis,
                    nowEpochMillis = clockEpochMillis(),
                    thresholdMillis = DETAIL_FRESHNESS_MILLIS,
                    isOnline = !effectiveOffline,
                    manualRefresh = false,
                    requiresVerificationOrUid = requiresOwnerVerification(book.identity.sourceId),
                )
                if (decision != FreshnessDecision.STALE_FETCH && useRetainedDetail?.invoke(cached.value) != false) {
                    if (selectedBook?.identity == book.identity) {
                        detailFetchedAtEpochMillis = cached.fetchedAtEpochMillis
                    }
                    return cached.value
                }
                staleCachePresent = true
            }
        }
        if (effectiveOffline) throw normalizedCacheMiss("detail")
        val active = lease ?: throw sourceNotOpenException()
        admitSourceRead(active)
        val pkg = active.active.packageInfo
        val durableOwner = try {
            SourceGatewayFactory.durableOwner(applicationContext, pkg)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            throw sessionSupersededException()
        }
        val targetKey = buildString {
            append(book.identity.remoteBookId)
            if (refreshMetadata) append(":refresh")
            if (useRetainedDetail != null) append(":cover")
        }
        val requestKey = SourceRequestKey(
            sourceId = book.identity.sourceId,
            durableOwner = durableOwner,
            ownerGeneration = coalescedOwnerGeneration(active, pkg),
            targetKey = targetKey,
            intent = SourceRequestIntent.DETAIL,
        )
        val callerContext = currentCoroutineContext().minusKey(Job).minusKey(ContinuationInterceptor)
        val refresh = refreshMetadata || useRetainedDetail != null || staleCachePresent
        val (detail, fetchedAt) = try {
            requestCoalescer.coalesce(requestKey) {
            withContext(callerContext) {
                admitSourceRead(active)
                val fetched = withSourceReadRefresh(enabled = refresh) {
                    active.client.detail(book.identity.remoteBookId, offlineOnly = false, admission = { admitSourceRead(active) })
                }
                if (fetched.summary.identity != book.identity) throw wrongDetailIdentity()
                val authority = normalizedAuthority(book.identity.sourceId)
                val resolved = if (refreshMetadata && fetched.summary.coverUrl.isNullOrBlank()) {
                    val retained = withContext(Dispatchers.IO) {
                        normalizedStore.readDetail(
                            identity = book.identity,
                            authority = authority,
                            expectedPackageRevision = pkg.packageSha256,
                            requirePackageRevision = pkg.sourcePolicy != null,
                            requireExplicitCoverPurpose = true,
                        )
                    }?.summary?.takeIf { !it.coverUrl.isNullOrBlank() && it.canonicalUrl == fetched.summary.canonicalUrl }
                    if (normalizedAuthority(book.identity.sourceId) != authority) throw sessionSupersededException()
                    if (retained == null) fetched else fetched.copy(
                        summary = fetched.summary.copy(
                            coverUrl = retained.coverUrl,
                            coverPurpose = retained.coverPurpose,
                        ),
                    )
                } else fetched
                admitSourceRead(active)
                val now = clockEpochMillis()
                writeNormalized(active) { commit ->
                    normalizedStore.writeDetail(
                        detail = resolved,
                        authority = normalizedAuthority(book.identity.sourceId),
                        packageRevision = pkg.packageSha256,
                        fetchedAtEpochMillis = now,
                        commit = commit,
                    )
                }
                resolved to now
            }
            }
        } catch (cancelled: CancellationException) {
            if (!cancelled.isCoalescedOwnerRetired()) throw cancelled
            currentCoroutineContext().ensureActive()
            admitSourceRead(active)
            throw sessionSupersededException()
        }
        admission()
        admitSourceRead(active)
        performWithCurrentSourceSession(active) {
            if (selectedBook?.identity == book.identity) {
                detailFetchedAtEpochMillis = fetchedAt
            }
        }
        return detail
    }

    private suspend fun loadDirectory(
        book: SourceBookSummary,
        offlineOnly: Boolean,
        lease: SourceSessionLease?,
        admitDirectoryRead: () -> Unit,
        observationCurrent: (() -> Boolean)? = null,
        directoryGeneration: Long? = null,
    ): SourceDirectory {
        admitDirectoryRead()
        val effectiveOffline = offlineOnly || !isOnlineCheck()
        if (effectiveOffline) {
            val active = sessionOwner.active()
            val authority = normalizedAuthority(book.identity.sourceId)
            val cached = withContext(Dispatchers.IO) { normalizedStore.readTimedDirectory(book.identity, authority) }
                ?: throw normalizedCacheMiss("directory")
            currentCoroutineContext().ensureActive()
            admitDirectoryRead()
            if (sessionOwner.active() != active || normalizedAuthority(book.identity.sourceId) != authority) throw sessionSupersededException()
            requireDirectoryIdentity(book, cached.value)
            if (selectedBook?.identity == book.identity && (observationCurrent == null || observationCurrent())) {
                directoryFetchedAtEpochMillis = cached.fetchedAtEpochMillis
            }
            return cached.value
        }
        val active = lease ?: throw sourceNotOpenException()
        admitSourceRead(active)
        admitDirectoryRead()
        val pkg = active.active.packageInfo
        val durableOwner = try {
            SourceGatewayFactory.durableOwner(applicationContext, pkg)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            throw sessionSupersededException()
        }
        val targetKey = directoryGeneration?.let { "${book.identity.remoteBookId}\u0000gen:$it" } ?: book.identity.remoteBookId
        val requestKey = SourceRequestKey(
            sourceId = book.identity.sourceId,
            durableOwner = durableOwner,
            ownerGeneration = coalescedOwnerGeneration(active, pkg),
            targetKey = targetKey,
            intent = SourceRequestIntent.DIRECTORY,
        )
        val callerContext = currentCoroutineContext().minusKey(Job).minusKey(ContinuationInterceptor)
        val (directory, fetchedAt) = try {
            requestCoalescer.coalesce(requestKey) {
            withContext(callerContext) {
                modern.withNativeDirectoryRequest(book.identity) {
                admitSourceRead(active)
                admitDirectoryRead()
                val projections = active.client.projections
                val directory = if ((pkg.sourcePolicy?.forum?.pageVersion ?: 1) >= 2 && projections != null) {
                    val fingerprint = SourceSearchStore.digest("${book.identity.sourceId}\u0000$durableOwner")
                    val epoch = normalizedStore.forumWriteEpoch(ForumCacheCodec.initialKey(book.identity, fingerprint))
                    nativeProjection {
                        projections.directory(
                            book.identity.remoteBookId,
                            offlineOnly = false,
                            admission = { admitSourceRead(active) },
                            admittedForumPage = { page, observationLease ->
                                if (selectedBook?.identity == book.identity &&
                                    (observationCurrent == null || observationCurrent())) {
                                    withContext(Dispatchers.Main.immediate) {
                                        admitSourceRead(active)
                                        admitDirectoryRead()
                                        val source = captureForumSource(
                                            pkg,
                                            book.identity,
                                            readAdmission = { admitSourceRead(active) },
                                            ownerCurrent = { hasCurrentSourceSession(active) },
                                        )
                                        try {
                                            if (source.fingerprint != fingerprint) throw sessionSupersededException()
                                            source.cacheDirectoryObservation(page, observationLease,
                                                NormalizedForumReaderStore(normalizedStore, source, readerMedia, book.canonicalUrl, epoch = epoch))
                                            admitSourceRead(active)
                                        } finally {
                                            source.close()
                                        }
                                    }
                                }
                            },
                        )
                    }
                } else {
                    active.client.directory(book.identity.remoteBookId, offlineOnly = false, admission = { admitSourceRead(active) })
                }
                requireDirectoryIdentity(book, directory)
                admitSourceRead(active)
                admitDirectoryRead()
                val now = clockEpochMillis()
                val authority = normalizedAuthority(book.identity.sourceId)
                writeNormalized(active) { commit ->
                    admitDirectoryRead()
                    normalizedStore.writeDirectory(
                        directory = directory,
                        authority = authority,
                        fetchedAtEpochMillis = now,
                        commit = commit,
                    )
                }
                admitSourceRead(active)
                admitDirectoryRead()
                if (pkg.sourcePolicy != null) modern.recordNativeDirectory(directory)
                directory to now
                }
            }
            }
        } catch (cancelled: CancellationException) {
            if (!cancelled.isCoalescedOwnerRetired()) throw cancelled
            currentCoroutineContext().ensureActive()
            admitSourceRead(active)
            admitDirectoryRead()
            throw sessionSupersededException()
        }
        admitDirectoryRead()
        if (observationCurrent != null && !observationCurrent()) {
            throw CancellationException("Directory observation retired")
        }
        admitSourceRead(active)
        performWithCurrentSourceSession(active) {
            if (selectedBook?.identity == book.identity && (observationCurrent == null || observationCurrent())) {
                directoryFetchedAtEpochMillis = fetchedAt
            }
        }
        return directory
    }

    private fun requireDirectoryIdentity(book: SourceBookSummary, directory: SourceDirectory) {
        if (directory.bookIdentity != book.identity) {
            throw SourceException(
                SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
                SourceDiagnostic(
                    correlationId = "directory-identity-mismatch",
                    stage = "directory-admission",
                    safeCode = "wrong-book-identity",
                ),
            )
        }
    }

    private fun wrongDetailIdentity() = SourceException(
        SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
        SourceDiagnostic(
            correlationId = "detail-identity-mismatch",
            stage = "detail-admission",
            safeCode = "wrong-book-identity",
        ),
    )

    private fun wrongChapterIdentity() = SourceException(
        SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
        SourceDiagnostic(
            correlationId = "chapter-identity-mismatch",
            stage = "chapter-admission",
            safeCode = "wrong-chapter-identity",
        ),
    )

    private suspend fun loadDocument(
        book: SourceBookSummary,
        chapter: SourceChapter,
        offlineOnly: Boolean,
        lease: SourceSessionLease?,
        authority: String?,
        admission: () -> Unit,
        refresh: Boolean = false,
        cacheChecked: Boolean = false,
        deferPersistAction: ((() -> Unit) -> Unit)? = null,
    ): ReaderDocument {
        if ((!refresh || offlineOnly) && (!cacheChecked || offlineOnly || pendingChapterWrites[book.identity to chapter.chapterId] != null)) {
            flushPendingChapterWrite(book.identity to chapter.chapterId)
            val document = withContext(Dispatchers.IO) {
                admission()
                normalizedStore.awaitDocumentWrites(book.identity, chapter.chapterId, authority)
                normalizedStore.readDocument(book.identity, chapter.chapterId, authority)
            }
            admission()
            if (document != null) return document
            if (offlineOnly) throw normalizedCacheMiss("chapter")
        }
        val active = lease ?: throw sourceNotOpenException()
        admitSourceRead(active)
        // A cache-only resume target carries no URL. Re-establish the exact row before any live body read.
        val fetchChapter = if (chapter.url.isNotBlank()) chapter else {
            fun exactRow(directory: SourceDirectory?) = directory?.chapters?.firstOrNull {
                it.chapterId == chapter.chapterId && it.url.isNotBlank()
            }
            exactRow(readerDirectory(book.identity)) ?: run {
                val directoryGeneration = directoryReadGeneration.incrementAndGet()
                val directory = withSourceReadRefresh(enabled = true) {
                    loadDirectory(book, offlineOnly = false, lease = active,
                        admitDirectoryRead = {
                            if (directoryGeneration != directoryReadGeneration.get()) throw CancellationException("Reader directory retired")
                            admission()
                        },
                        observationCurrent = { directoryGeneration == directoryReadGeneration.get() && selectedBook?.identity == book.identity },
                        directoryGeneration = directoryGeneration)
                }
                val exact = exactRow(directory) ?: throw SourceException(SourceErrorCode.EMPTY_SOURCE_RESPONSE,
                    SourceDiagnostic("reader-target-missing", "chapter-admission", "exact-directory-row-missing"))
                readerPublication(active).invoke {
                    admission()
                    if (directoryGeneration != directoryReadGeneration.get()) throw CancellationException("Reader directory retired")
                    directoryState = SourceBookState.Content(directory)
                    directoryContentOwner = controlledBrowserOwner(active.active.packageInfo)
                }
                exact
            }
        }
        val fence = normalizedStore.captureExplicitWriteEpoch(book.identity, fetchChapter.chapterId, authority)
        val document = withContext(Dispatchers.IO) {
            if (active.active.packageInfo.sourcePolicy != null) {
                modern.ensureNativeChapter(book.identity, fetchChapter)
                admission()
            }
            withSourceReadRefresh(enabled = refresh) {
                active.client.chapter(fetchChapter, book.identity.remoteBookId, offlineOnly = false, admission = {
                    admitSourceEnabled(active)
                    admission()
                })
            }
        }
        admitSourceEnabled(active)
        admission()
        if (document.identity.book != book.identity || document.identity.contentId != chapter.chapterId) {
            throw wrongChapterIdentity()
        }
        if (deferPersistAction != null) {
            val once = AtomicBoolean(false)
            deferPersistAction {
                if (once.compareAndSet(false, true)) {
                    persistInteractiveDocument(active, book, fetchChapter, document, authority, fence)
                }
            }
        } else {
            persistInteractiveDocument(active, book, fetchChapter, document, authority, fence)
        }
        admission()
        admitSourceRead(active)
        return document
    }

    private fun matchesSelection(book: SourceBookSummary, generation: Long): Boolean =
        selectionGeneration == generation && selectedBook?.identity == book.identity

    private fun normalizedCacheMiss(stage: String): SourceException = SourceException(
        code = SourceErrorCode.NETWORK_OFFLINE,
        diagnostic = SourceDiagnostic(
            correlationId = "offline-$stage",
            stage = "normalized-cache",
            safeCode = "$stage-miss",
        ),
    )

    fun sourceBecameUnavailable() {
        val unavailableSourceId = sessionOwner.active()?.packageInfo?.manifest?.sourceId?.value
            ?: homeCachePartition?.sourceId
            ?: selectedBook?.identity?.sourceId
        unavailableSourceId?.let {
            cancelPendingChapterWrites(it)
            requestCoalescer.cancelOwner(it)
            org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(it)
        }
        modern.retire()
        sessionOwner.closeActiveClient()
        resetReadingState()
        remoteLibrary.reset()
        homeCachePartition = null
        home.reset()
    }

    fun revalidateSourceAuthority() {
        sessionOwner.discardUntrusted()
        if (sessionOwner.hasUntrustedActivePackage()) sourceBecameUnavailable()
    }

    /** Dropping a retired mount is separate from package trust and never disables another source. */
    fun retireHandoverDisplay(packageInfo: VerifiedHxpPackage) {
        val sourceId = packageInfo.manifest.sourceId.value
        if (seededDetailNavigation?.identity?.sourceId == sourceId) seededDetailNavigation = null
        val generation = SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo)
        val homeRetired = homeCachePartition?.let { it.sourceId == sourceId && it.handoverGeneration != generation } == true
        val readingRetired = selectedBook?.identity?.sourceId == sourceId && (generation == null || readingHandoverGeneration != generation)
        if (generation != null && !homeRetired && !readingRetired && !sessionOwner.hasRetiredHandover(sourceId)) return
        org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(sourceId)
        cancelPendingChapterWrites(sourceId)
        requestCoalescer.cancelOwner(sourceId)
        if (homeRetired) {
            homeCachePartition = null
            home.reset()
        }
        sessionOwner.removeSource(sourceId) {
            modern.retire()
            resetReadingState()
            remoteLibrary.reset()
            home.reset()
        }
        if (readingRetired || selectedBook?.identity?.sourceId == sourceId) resetReadingState()
    }

    private suspend fun <T> sourceOrNull(block: suspend () -> T): T? = try {
        block()
    } catch (_: SourceException) {
        null
    }

    private suspend fun refreshHomeCredentialPartition(
        expected: HomeCachePartition,
        admission: (() -> Boolean)? = null,
    ): HomeCachePartition? {
        if (SourceGatewayFactory.ownerGeneration(applicationContext, expected.packageInfo) != expected.handoverGeneration) return null
        if (homeCachePartition != expected || admission?.invoke() == false) return null
        val updated = try {
            expected.copy(
                credentialRevision = withContext(Dispatchers.IO) {
                    SourceGatewayFactory.mediaCredentialRevision(applicationContext, expected.packageInfo)
                },
            )
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            return null
        }
        if (homeCachePartition != expected || admission?.invoke() == false) return null
        homeCachePartition = updated
        return updated
    }

    private suspend fun refreshHomeCredentialPartition(persistCurrentPage: Boolean, admission: (() -> Boolean)? = null) {
        val current = homeCachePartition ?: return
        val lease = captureSourceSessionLease(current.sourceId) ?: return
        if (lease.active.packageInfo.packageSha256 != current.packageRevision) return
        val updated = refreshHomeCredentialPartition(current, admission) ?: return
        if (!persistCurrentPage) return
        val pageState = (home.state as? SourceHomeViewState.Content)?.activePageState ?: return
        val page = pageState.page ?: return
        val missingMediaPurpose = home.activePageMissingMediaPurpose
        writeNormalized(lease) { commit ->
            normalizedStore.writeHome(
                sourceId = updated.sourceId,
                packageRevision = updated.packageRevision,
                credentialRevision = updated.credentialRevision,
                selectedFilters = pageState.selectedFilters,
                cursor = null,
                page = page,
                missingMediaPurpose = missingMediaPurpose,
                commit = commit,
            )
        }
    }

    /**
     * Persists a normalized snapshot without blocking the caller. The encode plus the durable write
     * (temp file, fsync, rename) must never run on the UI thread: callers reach this from a
     * LaunchedEffect, so the write would otherwise stall the frame between parse and render.
     */
    private suspend fun writeNormalized(lease: SourceSessionLease,
        block: suspend (commit: suspend (() -> Unit) -> Unit) -> Unit) {
        try {
            withContext(Dispatchers.IO) {
                if (lease.sourceEnabledRevision == null) requireCurrentSourceSession(lease) else admitSourceRead(lease)
                block { replace ->
                    SourceGatewayFactory.withSourcePublication(applicationContext) {
                        requireCurrentSourceSession(lease)
                        val publish: suspend () -> Unit = {
                            (applicationContext as TsuyomiApplication).sourceCredentials.withPublication {
                                requireCurrentSourceSession(lease)
                                currentCoroutineContext().ensureActive()
                                if (!performWithCurrentSourceSession(lease, replace))
                                    throw CancellationException("Normalized response owner retired")
                            }
                        }
                        val revision = lease.sourceEnabledRevision
                        if (revision == null) publish()
                        else library.withSourceEnabledRevision(lease.active.packageInfo.manifest.sourceId.value, revision) {
                            publish()
                        }
                    }
                }
                if (lease.sourceEnabledRevision == null) requireCurrentSourceSession(lease) else admitSourceRead(lease)
            }
        } catch (_: StorageException) {
            // Normalized replay is optional; source results remain valid without a local snapshot.
        }
    }

    suspend fun removeSource(sourceId: String) {
        if (seededDetailNavigation?.identity?.sourceId == sourceId) seededDetailNavigation = null
        org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(sourceId)
        cancelPendingChapterWrites(sourceId)
        requestCoalescer.cancelOwner(sourceId)
        SourceGatewayFactory.revokeExplicitForegroundVerification(sourceId)
        if (homeCachePartition?.sourceId == sourceId) homeCachePartition = null
        try {
            sessionOwner.removeSource(sourceId) {
                modern.retire()
                resetReadingState()
                remoteLibrary.reset()
                home.reset()
            }
        } finally {
            if (selectedBook?.identity?.sourceId == sourceId) resetReadingState()
            snapshotStore.removeSource(sourceId)
        }
    }

    private fun resetReadingState() {
        seededDetailNavigation = null
        pendingFavoriteAction = null
        selectionPending = false
        navigationSaveFailed = false
        progressKnown = false
        completedChaptersKnown = false
        selectionGeneration += 1
        directoryReadGeneration.incrementAndGet()
        detailState = SourceBookState.Loading
        detailFetchedAtEpochMillis = null
        detailContentOwner = null
        directoryState = SourceBookState.Loading
        directoryFetchedAtEpochMillis = null
        directoryContentOwner = null
        selectedBook = null
        readingHandoverGeneration = null
        selectedChapter = null
        readerSelectionId = null
        latestSnapshot = null
        completedChapterIds = emptySet()
        selectedReadingProgress = null
        discardChapterVerifiedPage()
        clearPreparedResumeLoad()
    }


    override fun close() {
        if (!closeInitiated.compareAndSet(false, true)) return
        closing = true
        requestCoalescer.cancelAll()
        coalescerScope.cancel()
        coverPresenter.close()
        home.close()
        val inFlight = pendingChapterWrites.values.toList()
        val modernDrain = modern.closeAsync()
        if (inFlight.isEmpty() && modernDrain == null) {
            sessionOwner.close()
            persistenceScope.cancel()
            return
        }
        persistenceScope.launch {
            try {
                withTimeoutOrNull(2_000L) {
                    inFlight.forEach { it.join() }
                    modernDrain?.join()
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    pendingChapterWrites.clear()
                    sessionOwner.close()
                    persistenceScope.cancel()
                }
            }
        }
    }

}

internal enum class ChapterCacheResult { CACHED, FAILED, CANCELLED }

enum class SourceRestorationTarget { SESSION, DETAIL, DIRECTORY, READER }
