/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.library.UpdateCoordinator
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.security.CredentialStorageException
import org.tsuyomi.shared.librarydomain.UpdateCandidate
import org.tsuyomi.shared.librarydomain.UpdateCandidateCapture
import org.tsuyomi.shared.librarydomain.UpdateProbe
import org.tsuyomi.shared.librarydomain.UpdatePublicationLease
import org.tsuyomi.shared.librarydomain.UpdateProbeResult
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.shared.sourcecontract.SourceId
import org.tsuyomi.shared.sourcecontract.SourceUpdateOutcome
import org.tsuyomi.shared.sourcecontract.SourceUpdateProbeResult
import org.tsuyomi.source.extensionmanager.ExtensionInstallException
import org.tsuyomi.source.extensionmanager.ExtensionInstaller
import org.tsuyomi.source.extensionmanager.HxpArchiveVerifier
import org.tsuyomi.source.extensionmanager.InstalledExtensionStore
import org.tsuyomi.source.extensionmanager.SourceExtensionClient
import org.tsuyomi.source.extensionmanager.SourceReadLease
import org.tsuyomi.source.extensionmanager.SourcePolicyNativeReadOperation
import org.tsuyomi.source.extensionmanager.SourceProjectionException
import org.tsuyomi.source.extensionmanager.SourceFailureCodeV1
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/**
 * Background-safe source owner. It never borrows an Activity-owned source session: every run reads
 * the active signed archive, while the probe captures a current lease that the coordinator rechecks
 * before durable commits.
 */
internal class UpdateSourceRuntime(
    context: Context,
    private val libraryRepository: RoomLibraryRepository,
    private val credentialAuthority: (Context, VerifiedHxpPackage) -> String = SourceGatewayFactory::searchCredentialAuthority,
) {
    private val applicationContext = context.applicationContext
    private val application = applicationContext as TsuyomiApplication
    private val repositoryClient = application.officialRepository

    internal suspend fun publishUpdate(commit: suspend () -> Boolean): Boolean =
        SourceGatewayFactory.withSourcePublication(applicationContext) {
            // The update store's bounded Room callback never dispatches to Main.
            application.sourceCredentials.withPublication(commit)
        }

    private val installer = ExtensionInstaller(
        verifier = HxpArchiveVerifier(OfficialRepositoryConfiguration.publisherKeys(repositoryClient, application)),
        store = InstalledExtensionStore(
            QuotaFileStore(
                roots = StorageRoots.from(applicationContext),
                root = StorageRoot.NO_BACKUP,
                namespace = "extensions",
                quota = StorageQuota(maxBytes = 64L * 1024 * 1024, maxEntries = 16),
            ),
        ),
        stagingDirectory = File(applicationContext.cacheDir, "hxp-update-staging"),
        packageExecutionTrust = application.packageTrust,
    )
    private val credentialRevisions = mutableMapOf<String, Pair<String, Long>>()

    /** Protected mirrors require a live native proof that this background owner never borrows. */
    suspend fun candidates(): UpdateCandidateCapture {
        val scoped = LinkedHashMap<BookIdentity.Remote, String>()
        libraryRepository.libraryEntries().forEach { entry ->
            (entry.book.identity as? BookIdentity.Remote)?.let { scoped.putIfAbsent(it, entry.book.title) }
        }
        val sourceStatuses = mutableMapOf<String, UpdateSourceStatus>()
        val unavailableMirrors = mutableMapOf<String, String>()
        for (binding in libraryRepository.remoteMirrorBindings()) {
            if (binding.frozen || libraryRepository.sourceRemotePolicy(binding.sourceId)?.sourceEnabled == false) continue
            val packageInfo = when (val status = sourceStatuses.getOrPut(binding.sourceId) { sourceStatus(binding.sourceId) }) {
                is UpdateSourceStatus.Ready -> status.source.packageInfo
                is UpdateSourceStatus.Unavailable -> {
                    if (status.reason != "source-disabled") unavailableMirrors[binding.sourceId] = status.reason
                    continue
                }
            }
            if (packageInfo.sourcePolicy != null) {
                unavailableMirrors[binding.sourceId] = "protected-mirror-proof-unavailable"
                continue
            }
            val snapshot = try {
                val owner = SourceGatewayFactory.durableOwner(applicationContext, packageInfo)
                libraryRepository.remoteMirrorSnapshot(binding.sourceId, expectedDurableOwner = owner)
                    ?.takeIf { SourceGatewayFactory.durableOwner(applicationContext, packageInfo) == owner }
            } catch (_: CredentialStorageException) {
                unavailableMirrors[binding.sourceId] = "source-credentials-unavailable"
                continue
            }
            if (snapshot?.binding?.frozen == true) continue
            if (snapshot == null) {
                unavailableMirrors[binding.sourceId] = "mirror-snapshot-unavailable"
                continue
            }
            snapshot.books.forEach { mirrorBook ->
                (mirrorBook.book.identity as? BookIdentity.Remote)?.let { scoped.putIfAbsent(it, mirrorBook.book.title) }
            }
        }
        val books = scoped.map { (identity, title) ->
            when (val status = sourceStatuses.getOrPut(identity.sourceId) { sourceStatus(identity.sourceId) }) {
                is UpdateSourceStatus.Ready -> UpdateCandidate(identity, title)
                is UpdateSourceStatus.Unavailable -> UpdateCandidate(
                    identity = identity,
                    title = title,
                    eligible = false,
                    reason = status.reason,
                )
            }
        }
        return UpdateCandidateCapture(books, unavailableMirrors)
    }

    suspend fun currentSource(sourceId: String, requireEnabled: Boolean = true): UpdateSource? = when (val status = sourceStatus(sourceId, requireEnabled)) {
        is UpdateSourceStatus.Ready -> status.source
        is UpdateSourceStatus.Unavailable -> null
    }


    internal suspend fun sourceStatus(sourceId: String, requireEnabled: Boolean = true): UpdateSourceStatus {
        val packageInfo = readVerifiedPackage(sourceId) ?: return UpdateSourceStatus.Unavailable("source-not-installed")
        val options = libraryRepository.sourceRemotePolicy(sourceId)
        if (requireEnabled && options?.sourceEnabled == false) return UpdateSourceStatus.Unavailable("source-disabled")
        if (!OfficialRepositoryConfiguration.isTrusted(packageInfo,
                OfficialRepositoryConfiguration.publisherKeys(repositoryClient, application), application.packageTrust)) {
            return UpdateSourceStatus.Unavailable("source-execution-not-approved")
        }
        val availability = libraryRepository.sourceAvailability(sourceId)
            ?: return UpdateSourceStatus.Unavailable("source-unavailable")
        if (!availability.available) return UpdateSourceStatus.Unavailable("source-unavailable")
        if (availability.verifiedVersion != packageInfo.manifest.version.original) {
            return UpdateSourceStatus.Unavailable("source-unverified")
        }
        val credentialRevision: String
        val credentialStorageRevision: String
        try {
            credentialRevision = credentialAuthority(applicationContext, packageInfo)
            credentialStorageRevision = SourceGatewayFactory.credentialStorageRevision(applicationContext, packageInfo)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return UpdateSourceStatus.Unavailable("source-credentials-unavailable")
        }
        val nativeRevision = synchronized(credentialRevisions) {
            val old = credentialRevisions[sourceId]
            if (old?.first == credentialStorageRevision) old.second else ((old?.second ?: 0L) + 1L).also {
                credentialRevisions[sourceId] = credentialStorageRevision to it
            }
        }
        return UpdateSourceStatus.Ready(
            UpdateSource(
                packageInfo = packageInfo,
                lease = UpdateSourceLease(
                    sourceId = sourceId,
                    sourceVersion = packageInfo.manifest.version.original,
                    packageSha256 = packageInfo.packageSha256,
                    sourceGeneration = availability.generation,
                    credentialRevision = credentialRevision,
                    credentialStorageRevision = credentialStorageRevision,
                    nativeCredentialRevision = nativeRevision,
                    effectiveGrantFingerprint = packageInfo.effectiveGrantFingerprint ?: installer.remoteCapabilitySetFingerprint(packageInfo),
                    sourceEnabledRevision = options?.sourceEnabledRevision ?: 0L,
                ),
            ),
        )
    }

    private suspend fun readVerifiedPackage(sourceId: String): VerifiedHxpPackage? = withContext(Dispatchers.IO) {
        try {
            repositoryClient?.cached()
        } catch (_: org.tsuyomi.source.extensionmanager.RepositoryCatalogException) {
            // Unknown repository publishers remain unavailable without disabling independent local keys.
        }
        try {
            installer.readVerifiedActive(SourceId(sourceId))
        } catch (_: ExtensionInstallException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** Runtime evidence that must remain unchanged through [UpdateCoordinator]'s commit boundaries. */
internal data class UpdateSourceLease(
    val sourceId: String,
    val sourceVersion: String,
    val packageSha256: String,
    val sourceGeneration: Long,
    val credentialRevision: String,
    val credentialStorageRevision: String,
    val nativeCredentialRevision: Long,
    val effectiveGrantFingerprint: String,
    val sourceEnabledRevision: Long = 0L,
)

internal data class UpdateSource(
    val packageInfo: VerifiedHxpPackage,
    val lease: UpdateSourceLease,
)

internal sealed interface UpdateSourceStatus {
    data class Ready(val source: UpdateSource) : UpdateSourceStatus
    data class Unavailable(val reason: String) : UpdateSourceStatus
}


/** Turns one signed source adapter check into storage-admissible update evidence. */
internal class UpdateSourceProbe(
    private val context: Context,
    private val runtime: UpdateSourceRuntime,
) : UpdateProbe {
    private val applicationContext = context.applicationContext
    private val checkedLease = AtomicReference<Pair<BookIdentity.Remote, UpdateSourceLease>?>(null)

    override suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult {
        checkedLease.set(null)
        val source = when (val status = runtime.sourceStatus(candidate.identity.sourceId)) {
            is UpdateSourceStatus.Ready -> status.source
            is UpdateSourceStatus.Unavailable -> return UpdateProbeResult.Unavailable(candidate.identity, status.reason)
        }
        checkedLease.set(candidate.identity to source.lease)
        suspend fun admitAuthority() {
            currentCoroutineContext().ensureActive()
            if (checkedLease.get() != (candidate.identity to source.lease) ||
                runtime.currentSource(candidate.identity.sourceId)?.lease != source.lease) {
                throw CancellationException("Source update authority retired")
            }
            currentCoroutineContext().ensureActive()
        }
        return try {
            val (native, verifiedGet) = Phase2SourceGateway.createSession(
                applicationContext,
                source.packageInfo,
                DirectActionTokenRegistry(),
            )
            admitAuthority()
            SourceExtensionClient.open(source.packageInfo, native, verifiedGet, nativeReadLease = { operation, bookId, chapter ->
                if (operation != SourcePolicyNativeReadOperation.UPDATE_CHECK || bookId != candidate.identity.remoteBookId || chapter != null) {
                    throw CancellationException("Source update identity mismatch")
                }
                admitAuthority()
                SourceReadLease(source.lease.sourceId, source.lease.packageSha256,
                    requireNotNull(source.lease.effectiveGrantFingerprint), source.lease.nativeCredentialRevision,
                    source.lease.sourceGeneration, source.lease.credentialRevision, ::admitAuthority)
            }).useAndAwait { client ->
                if (!client.supportsUpdateChecks) {
                    unavailable(candidate, previousAnchor, source.lease, "updates-not-supported")
                } else {
                    client.checkUpdates(candidate.identity.remoteBookId, previousAnchor, admission = ::admitAuthority).let { result ->
                        admitAuthority()
                        if (
                            result.identity != candidate.identity ||
                            result.sourceVersion != source.lease.sourceVersion ||
                            result.packageSha256 != source.lease.packageSha256
                        ) {
                            unavailable(candidate, previousAnchor, source.lease, "source-evidence-mismatch")
                        } else {
                            UpdateProbeResult.Checked(result, publicationLease(candidate.identity, source.lease))
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SourceException) {
            admitAuthority()
            val outcome = when (failure.code) {
                SourceErrorCode.NETWORK_TIMEOUT,
                SourceErrorCode.NETWORK_OFFLINE,
                SourceErrorCode.SESSION_REQUIRED,
                SourceErrorCode.VERIFICATION_REQUIRED,
                SourceErrorCode.EXTENSION_CANCELLED,
                -> SourceUpdateOutcome.UNAVAILABLE
                else -> SourceUpdateOutcome.FAILED
            }
            UpdateProbeResult.Checked(terminal(candidate, previousAnchor, source.lease, outcome, failure.code.reason()),
                publicationLease(candidate.identity, source.lease))
        } catch (failure: SourceProjectionException) {
            if (failure.code == SourceFailureCodeV1.CANCELLED) {
                throw CancellationException("Source update check cancelled").apply { initCause(failure) }
            }
            admitAuthority()
            val unavailable = failure.code in setOf(SourceFailureCodeV1.UNSUPPORTED, SourceFailureCodeV1.UPGRADE_REQUIRED,
                SourceFailureCodeV1.LOGIN_REQUIRED, SourceFailureCodeV1.SESSION_EXPIRED, SourceFailureCodeV1.VERIFICATION_REQUIRED,
                SourceFailureCodeV1.RATE_LIMITED, SourceFailureCodeV1.SERVER_UNAVAILABLE, SourceFailureCodeV1.MAINTENANCE)
            UpdateProbeResult.Checked(terminal(candidate, previousAnchor, source.lease,
                if (unavailable) SourceUpdateOutcome.UNAVAILABLE else SourceUpdateOutcome.FAILED,
                "source-${failure.code.wireValue}.update-check"), publicationLease(candidate.identity, source.lease))
        } catch (_: Throwable) {
            admitAuthority()
            UpdateProbeResult.Checked(
                terminal(candidate, previousAnchor, source.lease, SourceUpdateOutcome.FAILED, "source-check-failed"),
                publicationLease(candidate.identity, source.lease),
            )
        }
    }


    private fun publicationLease(identity: BookIdentity.Remote, checked: UpdateSourceLease) = UpdatePublicationLease(
        identity, checked.sourceVersion, checked.packageSha256, checked.sourceGeneration, checked.effectiveGrantFingerprint,
        runtime::publishUpdate,
    ) {
        currentCoroutineContext().ensureActive()
        checkedLease.get() == (identity to checked) && runtime.currentSource(identity.sourceId)?.lease == checked
    }

    private fun unavailable(
        candidate: UpdateCandidate,
        previousAnchor: String?,
        lease: UpdateSourceLease,
        reason: String,
    ): UpdateProbeResult.Checked = UpdateProbeResult.Checked(
        terminal(candidate, previousAnchor, lease, SourceUpdateOutcome.UNAVAILABLE, reason),
        publicationLease(candidate.identity, lease),
    )

    private fun terminal(
        candidate: UpdateCandidate,
        previousAnchor: String?,
        lease: UpdateSourceLease,
        outcome: SourceUpdateOutcome,
        reason: String,
    ) = SourceUpdateProbeResult(
        identity = candidate.identity,
        sourceVersion = lease.sourceVersion,
        packageSha256 = lease.packageSha256,
        checkedAt = System.currentTimeMillis(),
        outcome = outcome,
        previousAnchor = previousAnchor,
        anchor = null,
        chapters = emptyList(),
        newChapterIds = emptyList(),
        lastUpdatedDate = null,
        reason = reason,
    )

    private fun SourceErrorCode.reason(): String = "source-${name.lowercase().replace('_', '-')}"
}
