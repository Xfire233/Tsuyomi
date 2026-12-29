/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostNetworkError
import kotlinx.coroutines.withContext
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.*

internal class ForumReadAuthority(val lease: SourceReadLease,
    val writeEpoch: NormalizedSourceStore.ExpectedExplicitWriteEpoch? = null,
    val commit: suspend (suspend () -> Unit) -> Unit)

/** One captured installed SDK owner. Neither a source name nor a directory enables forum reading. */
internal class InstalledForumReaderSource(
    val packageInfo: VerifiedHxpPackage,
    val book: BookIdentity.Remote,
    private val client: SourceExtensionClient,
    private val readLease: SourceReadLease,
    val credentialPartition: String,
    private val current: () -> Boolean,
    private val atomicCommit: ((() -> Unit) -> Boolean),
    private val captureReadAuthority: suspend () -> ForumReadAuthority,
) : ForumReaderSource {
    private val policy = requireNotNull(packageInfo.sourcePolicy?.forum)
    private val verifierVersion = when (policy.pageVersion) {
        1 -> 1
        2 -> 2
        3 -> 3
        else -> error("Unsupported authenticated forum page version")
    }
    override val capabilities = ForumReaderCapabilities(
        SourcePolicyForumMode.OWNER in policy.modes,
        SourcePolicyForumMode.REPLIES in policy.modes,
        policy.ownerCatalogueCandidates,
    )
    override val limits = policy.limits.let {
        ForumReaderLimits(it.maxCandidates, it.maxDistinctPagesPerBuild, it.maxPhysicalPagesPerSpan,
            it.maxPostsPerOperation, it.maxNormalizedBytesPerOperation, it.deadlineMs.toLong())
    }
    val ownerGeneration: Long get() = readLease.ownerGeneration
    val fingerprint = SourceSearchStore.digest("${book.sourceId}\u0000$credentialPartition")
    @Volatile private var closed = false
    fun close() { closed = true }
    fun isCurrent(): Boolean = !closed && current()
    override fun isCurrent(lease: ForumSourceLease): Boolean = lease.verifierVersion == verifierVersion && isCurrent() &&
        lease.book == book && lease.threadId == book.remoteBookId &&
        lease.packageRevision == packageInfo.packageSha256 &&
        lease.grantRevision == readLease.effectiveGrantFingerprint &&
        lease.credentialRevision == credentialPartition && lease.sourceFingerprint == fingerprint

    /** Cached-content compatibility only. This does not admit an old request or SDK handle. */
    fun rebindCachedLease(lease: ForumSourceLease): ForumSourceLease? = lease.takeIf {
        (it.verifierVersion == verifierVersion || verifierVersion == 3 && it.verifierVersion == 2) &&
            it.book == book && it.threadId == book.remoteBookId &&
            it.credentialRevision == credentialPartition && it.sourceFingerprint == fingerprint
    }?.copy(packageRevision = packageInfo.packageSha256, grantRevision = readLease.effectiveGrantFingerprint,
        verifierVersion = verifierVersion)

    fun lease(page: ForumPageResult): ForumSourceLease {
        require(page.book == book && page.threadId == book.remoteBookId && page.physicalPage == 1)
        return ForumSourceLease(book, page.threadId, packageInfo.packageSha256,
            readLease.effectiveGrantFingerprint, credentialPartition, fingerprint,
            page.navigation.revision, page.ownerId, verifierVersion)
    }

    /** Persist the SDK's admitted physical observation, not a raw response or a guessed chapter body. */
    suspend fun cacheDirectoryObservation(page: SourceForumPage, observationLease: SourceReadLease,
        store: org.tsuyomi.reader.engine.ForumReaderStore) {
        observationLease.admit()
        readLease.admit()
        if (!isCurrent() || !readLease.sameAuthority(observationLease)) throw CancellationException("Forum directory observation retired")
        require(page.schemaVersion == verifierVersion && page.physicalPage == 1 && page.pageComplete)
        val normalized = page.toReaderPage(book)
        val capturedLease = lease(normalized)
        val authority = captureReadAuthority()
        if (!authority.lease.sameAuthority(observationLease)) throw CancellationException("Forum directory publication authority changed")
        val operation = CapturedOperation(authority).also { it.networkUsed = true }
        val fence = org.tsuyomi.reader.engine.ForumCacheWriteFence(capturedLease, observationLease.ownerGeneration, 0,
            networkAdmission = { throw CancellationException("Directory observation cannot fetch resources") },
            commit = { action ->
                observationLease.admit()
                operation.commit {
                    observationLease.admit()
                    if (!isCurrent(capturedLease)) throw CancellationException("Forum directory publication retired")
                    action()
                }
            }, isCurrent = { isCurrent(capturedLease) })
        store.writePage(capturedLease, normalized, fence)
        observationLease.admit()
        operation.admit()
    }

    /** Called under the session owner's lock, on the same dispatcher as controller retirement. */
    fun commit(fence: org.tsuyomi.reader.engine.ForumCacheWriteFence, action: () -> Unit) {
        if (!atomicCommit {
                if (!isCurrent(fence.lease) || !fence.isCurrent()) throw CancellationException("Forum cache owner retired")
                action()
            }) throw CancellationException("Forum cache session retired")
    }
    private inner class CapturedOperation(val authority: ForumReadAuthority) : ForumReaderOperation {
        val owner = this@InstalledForumReaderSource
        @Volatile var networkUsed = false
        override suspend fun admit() {
            if (!isCurrent()) throw CancellationException("Forum operation owner retired")
            if (networkUsed) authority.lease.admit()
        }
        override suspend fun admitNetwork() { networkUsed = true; admit() }
        override suspend fun commit(action: suspend () -> Unit) {
            admit()
            val publish: suspend () -> Unit = { if (!isCurrent()) throw CancellationException("Forum cache owner retired"); action() }
            if (networkUsed) authority.commit(publish) else publish()
        }
        override fun publish(action: () -> Unit) {
            if (!atomicCommit {
                    if (!isCurrent()) throw CancellationException("Forum publication owner retired")
                    action()
                }) throw CancellationException("Forum publication session retired")
        }
    }

    override suspend fun captureOperation(): ForumReaderOperation = CapturedOperation(captureReadAuthority()).also { it.admit() }

    fun writeEpoch(acquisition: ForumReaderOperation?) = (acquisition as? CapturedOperation)?.authority?.writeEpoch

    private suspend fun networkLease(operation: ForumReaderOperation): SourceReadLease {
        val captured = operation as? CapturedOperation ?: throw CancellationException("Foreign forum operation")
        if (captured.owner !== this) throw CancellationException("Foreign forum operation")
        captured.admitNetwork()
        return captured.authority.lease
    }


    override suspend fun load(target: ForumPageTarget, offlineOnly: Boolean, remainingMillis: Long,
        operation: ForumReaderOperation): ForumPageResult {
        if (offlineOnly) throw ForumEvidenceException(ForumEvidenceFailureKind.INCOMPLETE)
        if (remainingMillis <= 0) throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
        if (!isCurrent()) throw CancellationException("Forum source retired")
        val operationLease = networkLease(operation)
        return try {
            withTimeout(remainingMillis) {
                withContext(Dispatchers.IO) {
                    // Includes admission, resolver GET, physical GET, parsing and publication.
                    val operation = client.beginForumV1(operationLease, book.remoteBookId, book.remoteBookId)
                    val sdkTarget = when (target) {
                        is ForumPageTarget.PhysicalPage -> SourceForumTargetV1.PhysicalPage(target.page)
                        is ForumPageTarget.Post -> SourceForumTargetV1.Post(target.pid)
                    }
                    val page = client.forumPage(operation, sdkTarget, remainingMillis)
                    client.admitForumPublication(operation)
                    if (!isCurrent()) throw CancellationException("Forum publication retired")
                    page.toReaderPage(book)
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
        } catch (failure: HostNetworkException) {
            throw networkFailure(failure)
        } catch (failure: SourceProjectionException) {
            when (failure.code) {
                SourceFailureCodeV1.CAPPED -> throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
                SourceFailureCodeV1.INCOMPLETE -> throw ForumEvidenceException(ForumEvidenceFailureKind.INCOMPLETE)
                SourceFailureCodeV1.MALFORMED, SourceFailureCodeV1.INVALID_INPUT ->
                    throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
                SourceFailureCodeV1.CANCELLED -> throw CancellationException("Forum operation retired")
                else -> nativeProjection { throw failure }
            }
        }
    }

    override suspend fun resolvePostPage(pid: String, remainingMillis: Long, operation: ForumReaderOperation): Int = try {
        val operationLease = networkLease(operation)
        withTimeout(remainingMillis) {
            withContext(Dispatchers.IO) {
                if (!isCurrent()) throw CancellationException("Forum resolver retired")
                val operation = client.beginForumV1(operationLease, book.remoteBookId, book.remoteBookId)
                val resolved = client.forumResolvePostV1(operation, pid, remainingMillis)
                client.admitForumPublication(operation)
                if (!isCurrent()) throw CancellationException("Forum resolver publication retired")
                resolved.physicalPage
            }
        }
    } catch (_: TimeoutCancellationException) { throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED) }
    catch (failure: HostNetworkException) { throw networkFailure(failure) }
    catch (failure: SourceProjectionException) {
        when (failure.code) {
            SourceFailureCodeV1.CAPPED -> throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
            SourceFailureCodeV1.INCOMPLETE -> throw ForumEvidenceException(ForumEvidenceFailureKind.INCOMPLETE)
            SourceFailureCodeV1.MALFORMED, SourceFailureCodeV1.INVALID_INPUT ->
                throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
            SourceFailureCodeV1.CANCELLED -> throw CancellationException("Forum resolver retired")
            else -> nativeProjection { throw failure }
        }
    }

    override suspend fun resolveStoryBoundary(lease: ForumSourceLease, remainingMillis: Long,
        operation: ForumReaderOperation, admittedPostPage: suspend (String) -> Int?): ForumStoryBoundary? {
        if (!isCurrent(lease)) throw CancellationException("Forum boundary retired")
        if (remainingMillis <= 0) throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
        val ownerContext = currentCoroutineContext().minusKey(Job)
        val operationLease = networkLease(operation)
        return try {
            withTimeout(remainingMillis) {
                withContext(Dispatchers.IO) {
                    val operation = client.beginForumV1(operationLease, book.remoteBookId, book.remoteBookId)
                    val boundary = client.forumBoundaryV1(operation, lease.ownerId, remainingMillis) { pid ->
                        // Retained engine pages belong to the caller, not this IO dispatcher; keep the active timeout/cancellation Job.
                        withContext(ownerContext) { admittedPostPage(pid) }
                    }
                    client.admitForumPublication(operation)
                    if (!isCurrent(lease)) throw CancellationException("Forum boundary publication retired")
                    ForumStoryBoundary(lease, boundary.endPid, boundary.physicalPage, when (boundary.kind) {
                        "explicitEnd" -> ForumStoryBoundaryKind.EXPLICIT_END
                        "lastOwner" -> ForumStoryBoundaryKind.LAST_OWNER
                        else -> throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
                    })
                }
            }
        } catch (_: TimeoutCancellationException) { throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED) }
        catch (failure: HostNetworkException) { throw networkFailure(failure) }
        catch (failure: SourceProjectionException) {
            when (failure.code) {
                SourceFailureCodeV1.CAPPED -> throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
                SourceFailureCodeV1.INCOMPLETE -> throw ForumEvidenceException(ForumEvidenceFailureKind.INCOMPLETE)
                SourceFailureCodeV1.UNSUPPORTED -> null
                SourceFailureCodeV1.CANCELLED -> throw CancellationException("Forum boundary retired")
                SourceFailureCodeV1.MALFORMED, SourceFailureCodeV1.INVALID_INPUT -> throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
                else -> nativeProjection { throw failure }
            }
        }
    }

    private fun networkFailure(failure: HostNetworkException): SourceException {
        val code = when (failure.error) {
            HostNetworkError.TIMEOUT -> SourceErrorCode.NETWORK_TIMEOUT
            HostNetworkError.OFFLINE, HostNetworkError.OFFLINE_MISS -> SourceErrorCode.NETWORK_OFFLINE
            HostNetworkError.DISALLOWED_ORIGIN -> SourceErrorCode.ORIGIN_NOT_GRANTED
            HostNetworkError.RESPONSE_LIMIT -> SourceErrorCode.NETWORK_RESPONSE_TOO_LARGE
            HostNetworkError.REDIRECT_DISALLOWED, HostNetworkError.REDIRECT_LIMIT -> SourceErrorCode.NETWORK_REDIRECT_DISALLOWED
            else -> SourceErrorCode.EXTENSION_RUNTIME_FAILURE
        }
        return SourceException(code, SourceDiagnostic(failure.diagnosticId, "forum-read", failure.error.name.lowercase()))
    }

    override fun isMediaGranted(url: String, purpose: MediaPurpose): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" && uri.userInfo == null && uri.host != null && uri.fragment == null &&
            (purpose == MediaPurpose.PUBLIC ||
                HttpsOrigin("https://${uri.host}${if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"}") in
                    packageInfo.manifest.capabilities.network.origins)
    }.getOrDefault(false)
}

internal fun SourceForumPage.toReaderPage(expectedBook: BookIdentity.Remote): ForumPageResult {
    require(sourceId == expectedBook.sourceId && remoteBookId == expectedBook.remoteBookId && threadId == remoteBookId)
    require(navigation.sourceId == sourceId && navigation.remoteBookId == remoteBookId && navigation.threadId == threadId)
    require(candidates.size <= 256 || schemaVersion >= 2)
    require(schemaVersion != 3 || postOrder != null)
    return ForumPageResult(expectedBook, threadId, physicalPage, ownerId, pageComplete, nextPhysicalPage, threadEnd,
        document, ForumThreadNavigation(expectedBook, threadId, navigation.revision, navigation.catalogueEntries.map {
            ForumNavigationEntry(it.entryId, it.label, it.contentId, it.physicalPage, it.order,
                when (it.selectionRole) {
                    "canonical" -> ForumSelectionRole.CANONICAL
                    "alias" -> ForumSelectionRole.ALIAS
                    else -> error("Unknown admitted forum selection role")
                }, it.postId)
        }), postPresentation.map { ForumPostPresentation(it.postId, it.avatarUrl, it.signature, it.avatarPurpose) },
        candidates.map { ForumCatalogueCandidate(it.entryId, it.label, it.startPid, it.provenancePostId, it.displayOrder, it.nextStartPid) },
        candidatesComplete, catalogueSource, when (val cover = coverEvidence) {
            is SourceForumCoverV1.Present -> ForumCoverEvidence.Present(cover.url, cover.postId, cover.purpose)
            SourceForumCoverV1.Absent -> ForumCoverEvidence.Absent
            SourceForumCoverV1.Unresolved -> ForumCoverEvidence.Unresolved
        }, normalizedBytes, catalogueBoundariesAvailable = schemaVersion >= 2, postOrder = postOrder)
}
