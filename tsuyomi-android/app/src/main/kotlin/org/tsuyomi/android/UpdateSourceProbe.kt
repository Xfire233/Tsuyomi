/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.tsuyomi.core.database.ReadableMirrorOwner
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.library.UpdateCoordinator
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.security.CredentialStorageException
import org.tsuyomi.shared.librarydomain.UpdateAccess
import org.tsuyomi.shared.librarydomain.UpdateReadAuthority
import org.tsuyomi.shared.librarydomain.UpdateMirrorMembership
import org.tsuyomi.shared.librarydomain.UpdateRequest
import org.tsuyomi.shared.librarydomain.UpdateResultScope
import org.tsuyomi.shared.librarydomain.UpdateSourceAdmission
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
import org.tsuyomi.source.extensionmanager.ExtensionInstallError
import org.tsuyomi.source.extensionmanager.ExtensionInstallException
import org.tsuyomi.source.extensionmanager.ExtensionInstaller
import org.tsuyomi.source.extensionmanager.HxpArchiveVerifier
import org.tsuyomi.source.extensionmanager.HxpVerificationError
import org.tsuyomi.source.extensionmanager.HxpVerificationException
import org.tsuyomi.source.extensionmanager.RepositoryCatalog
import org.tsuyomi.source.extensionmanager.RepositoryCatalogException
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
) : UpdateAccess {
    private val applicationContext = context.applicationContext
    private val application = applicationContext as TsuyomiApplication
    private val repositoryClient = application.officialRepository

    override val changes get() = application.sourceCredentials.handoverChanges

    override suspend fun <T> publish(action: suspend () -> T): T =
        SourceGatewayFactory.withSourcePublication(applicationContext) {
            application.sourceCredentials.withPublication(action)
        }

    override suspend fun current(sourceId: String): UpdateSourceAdmission = when (val status = sourceStatus(sourceId)) {
        is UpdateSourceStatus.Unavailable -> UpdateSourceAdmission(null, unavailableReason = status.reason)
        is UpdateSourceStatus.Ready -> UpdateSourceAdmission(
            read = requireNotNull(status.source.lease.updateReadAuthority),
            mirror = status.source.lease.let { lease ->
                val owner = lease.durableOwner
                val alignment = lease.resultCacheScope
                if (!owner.isNullOrBlank() && !alignment.isNullOrBlank()) {
                    UpdateMirrorMembership(owner, alignment)
                } else {
                    null
                }
            },
            publicationStamp = status.source.lease.handoverGeneration,
            unavailableReason = "updates-not-supported".takeIf {
                status.source.packageInfo.manifest.capabilities.updateCheck?.version != 2
            },
        )
    }
    private val extensionStore get() = application.installedExtensions
    private val publisherKeys by lazy { OfficialRepositoryConfiguration.publisherKeys(repositoryClient, application) }
    private val installer by lazy {
        ExtensionInstaller(
            verifier = HxpArchiveVerifier(publisherKeys),
            store = extensionStore,
            stagingDirectory = File(applicationContext.cacheDir, "hxp-update-staging"),
            packageExecutionTrust = application.packageTrust,
        )
    }
    private val credentialRevisions = mutableMapOf<String, Pair<String, Long>>()
    @Volatile
    private var repositoryCatalogWarmed = false
    suspend fun candidates(request: UpdateRequest = UpdateRequest()): UpdateCandidateCapture {
        val pinnedCandidates = libraryRepository.libraryEntries().mapNotNull { entry ->
            val identity = entry.book.identity as? BookIdentity.Remote ?: return@mapNotNull null
            if (!request.includes(identity.sourceId)) return@mapNotNull null
            // Independently pinned local entries keep their local title for update reports.
            UpdateCandidate(identity, entry.book.title)
        }
        val mirrorRootIds = libraryRepository.remoteMirrorSourceRoots().keys
        // A mirror needs a queryable binding. Installed archives alone are not candidates.
        val candidateMirrorSourceIds = mirrorRootIds.filter(request::includes)
        val mirrorCandidates = mutableListOf<UpdateCandidate>()
        val unavailableMirrors = linkedMapOf<String, String>()
        for (sourceId in candidateMirrorSourceIds) {
            when (val status = sourceStatus(sourceId)) {
                is UpdateSourceStatus.Unavailable -> unavailableMirrors[sourceId] = status.reason
                is UpdateSourceStatus.Ready -> {
                    val lease = status.source.lease
                    val owner = lease.durableOwner
                    val alignment = lease.resultCacheScope
                    val mirror = if (!owner.isNullOrBlank() && !alignment.isNullOrBlank()) {
                        UpdateMirrorMembership(owner, alignment)
                    } else {
                        null
                    }
                    if (mirror == null) {
                        if (!owner.isNullOrBlank() &&
                            libraryRepository.activeMirrorEntries(mapOf(sourceId to owner)).isNotEmpty()
                        ) {
                            unavailableMirrors[sourceId] = "mirror-reverification-required"
                        }
                        continue
                    }
                    val alignedBinding = libraryRepository.remoteMirrorBindings(
                        mapOf(sourceId to ReadableMirrorOwner(mirror.durableOwner, mirror.alignment)),
                    ).firstOrNull()
                    if (alignedBinding == null) {
                        if (libraryRepository.mirrorSnapshotUpdatedAt(sourceId, mirror.durableOwner) != null) {
                            unavailableMirrors[sourceId] = "mirror-reverification-required"
                        }
                        continue
                    }
                    if (alignedBinding.frozen) {
                        unavailableMirrors[sourceId] = "mirror-frozen"
                        continue
                    }
                    for (entry in libraryRepository.activeMirrorEntries(mapOf(sourceId to mirror.durableOwner))) {
                        val identity = entry.book.identity as? BookIdentity.Remote ?: continue
                        mirrorCandidates += UpdateCandidate(
                            identity = identity,
                            title = entry.book.title,
                            localPin = false,
                            mirror = mirror,
                            readAuthority = lease.updateReadAuthority,
                        )
                    }
                }
            }
        }
        return UpdateCandidateCapture(pinnedCandidates + mirrorCandidates, unavailableMirrors)
    }

    suspend fun currentSource(
        sourceId: String,
        requireEnabled: Boolean = true,
        preverified: VerifiedHxpPackage? = null,
    ): UpdateSource? = when (val status = sourceStatus(sourceId, requireEnabled, preverified)) {
        is UpdateSourceStatus.Ready -> status.source
        is UpdateSourceStatus.Unavailable -> null
    }

    internal suspend fun matchesCurrentLease(source: UpdateSource): Boolean {
        if (!matchesCurrentLeasePackageAndAvailability(source)) return false
        val options = libraryRepository.sourceRemotePolicy(source.lease.sourceId)
        if (options?.sourceEnabled == false ||
            (options?.sourceEnabledRevision ?: 0L) != source.lease.sourceEnabledRevision
        ) {
            return false
        }
        return matchesCurrentLeaseCredentials(source)
    }

    internal suspend fun matchesCurrentLeaseWithoutPolicy(source: UpdateSource): Boolean =
        matchesCurrentLeasePackageAndAvailability(source) && matchesCurrentLeaseCredentials(source)

    private suspend fun matchesCurrentLeasePackageAndAvailability(source: UpdateSource): Boolean {
        val pkg = source.packageInfo
        val sourceId = source.lease.sourceId
        if (pkg.manifest.sourceId.value != sourceId || pkg.packageSha256 != source.lease.packageSha256 ||
            extensionStore.recoveryPending() || !extensionStore.isCurrent(pkg) ||
            !OfficialRepositoryConfiguration.isTrusted(pkg, publisherKeys, application.packageTrust)
        ) {
            return false
        }
        val availability = libraryRepository.sourceAvailability(sourceId) ?: return false
        if (!availability.available ||
            availability.verifiedVersion != source.lease.sourceVersion ||
            availability.generation != source.lease.sourceGeneration
        ) {
            return false
        }
        return SourceGatewayFactory.ownerGeneration(applicationContext, pkg) == source.lease.handoverGeneration
    }

    private fun matchesCurrentLeaseCredentials(source: UpdateSource): Boolean {
        val pkg = source.packageInfo
        return try {
            credentialAuthority(applicationContext, pkg) == source.lease.credentialRevision &&
                SourceGatewayFactory.credentialStorageRevision(applicationContext, pkg) == source.lease.credentialStorageRevision &&
                SourceGatewayFactory.mirrorAlignment(applicationContext, pkg) == source.lease.resultCacheScope
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
    }

    internal suspend fun sourceStatus(
        sourceId: String,
        requireEnabled: Boolean = true,
        preverified: VerifiedHxpPackage? = null,
    ): UpdateSourceStatus {
        val preverifiedTrusted = preverified?.takeIf {
            it.manifest.sourceId.value == sourceId &&
                !extensionStore.recoveryPending() &&
                OfficialRepositoryConfiguration.isTrusted(it, publisherKeys, application.packageTrust)
        }
        if (preverifiedTrusted != null && !extensionStore.matchesCurrentArchive(preverifiedTrusted)) {
            return UpdateSourceStatus.Unavailable("source-unavailable")
        }
        val packageInfo = preverifiedTrusted ?: readVerifiedPackage(sourceId)
            ?: return UpdateSourceStatus.Unavailable("source-not-installed")
        val options = libraryRepository.sourceRemotePolicy(sourceId)
        if (requireEnabled && options?.sourceEnabled == false) return UpdateSourceStatus.Unavailable("source-disabled")
        if (preverifiedTrusted == null &&
            (!extensionStore.isCurrent(packageInfo) || !OfficialRepositoryConfiguration.isTrusted(packageInfo, publisherKeys, application.packageTrust))
        ) {
            return UpdateSourceStatus.Unavailable("source-execution-not-approved")
        }
        val handoverGeneration = SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo)
        if (handoverGeneration == null)
            return UpdateSourceStatus.Unavailable("source-reverification-required")
        val availability = libraryRepository.sourceAvailability(sourceId)
            ?: return UpdateSourceStatus.Unavailable("source-unavailable")
        if (!availability.available) return UpdateSourceStatus.Unavailable("source-unavailable")
        if (availability.verifiedVersion != packageInfo.manifest.version.original) {
            return UpdateSourceStatus.Unavailable("source-unverified")
        }
        val credentialRevision: String
        val credentialStorageRevision: String
        val resultCacheScope: String?
        val durableOwner: String?
        val resultScope: UpdateResultScope
        try {
            credentialRevision = credentialAuthority(applicationContext, packageInfo)
            credentialStorageRevision = SourceGatewayFactory.credentialStorageRevision(applicationContext, packageInfo)
            resultCacheScope = SourceGatewayFactory.mirrorAlignment(applicationContext, packageInfo)
            val capabilities = packageInfo.manifest.capabilities
            val mirrorCapable = packageInfo.hasWebsiteFavorites || packageInfo.sourcePolicy?.favorites != null
            durableOwner = if (capabilities.cookies.origins.isNotEmpty() || capabilities.webLogin.enabled || mirrorCapable) {
                SourceGatewayFactory.durableOwner(applicationContext, packageInfo)
            } else {
                null
            }
            resultScope = if (capabilities.cookies.origins.isEmpty() && !capabilities.webLogin.enabled) {
                // The signed native gateway cannot attach, import or evolve any site credentials.
                UpdateResultScope.Public
            } else {
                val owner = requireNotNull(durableOwner)
                UpdateResultScope.Owner(if (resultCacheScope != null) owner else {
                    // No authenticated handover lineage: do not reuse an unproven prior login's baseline.
                    SourceSearchStore.digest("legacy-update-owner-v1\u0000$owner\u0000$credentialStorageRevision")
                })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return UpdateSourceStatus.Unavailable("source-credentials-unavailable")
        }
        if (SourceGatewayFactory.ownerGeneration(applicationContext, packageInfo) != handoverGeneration)
            return UpdateSourceStatus.Unavailable("source-reverification-required")
        if (!extensionStore.isCurrent(packageInfo)) return UpdateSourceStatus.Unavailable("source-unavailable")
        val nativeRevision = synchronized(credentialRevisions) {
            val old = credentialRevisions[sourceId]
            if (old?.first == credentialStorageRevision) old.second else ((old?.second ?: 0L) + 1L).also {
                credentialRevisions[sourceId] = credentialStorageRevision to it
            }
        }
        val grant = packageInfo.effectiveGrantFingerprint ?: installer.remoteCapabilitySetFingerprint(packageInfo)
        val authority = UpdateReadAuthority(resultScope, SourceSearchStore.digest(listOf(
            packageInfo.packageSha256, grant, availability.generation.toString(), (options?.sourceEnabledRevision ?: 0).toString(),
            handoverGeneration.takeIf { resultCacheScope != null && resultScope != UpdateResultScope.Public }.orEmpty(),
            (resultScope as? UpdateResultScope.Owner)?.durableOwner.orEmpty(),
            credentialStorageRevision.takeUnless { resultScope == UpdateResultScope.Public }.orEmpty(),
        ).joinToString("\u0000")))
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
                    effectiveGrantFingerprint = grant,
                    sourceEnabledRevision = options?.sourceEnabledRevision ?: 0L,
                    handoverGeneration = handoverGeneration,
                    resultCacheScope = resultCacheScope,
                    updateReadAuthority = authority,
                    durableOwner = durableOwner,
                ),
            ),
        )
    }

    private suspend fun readVerifiedPackage(sourceId: String): VerifiedHxpPackage? = withContext(Dispatchers.IO) {
        fun warmCatalog(): RepositoryCatalog? = try {
            repositoryClient?.cached().also { repositoryCatalogWarmed = true }
        } catch (failure: RepositoryCatalogException) {
            (failure.cause as? CancellationException)?.let { throw it }
            // Independent local keys remain usable without a repository catalog.
            null
        }
        val alreadyWarm = repositoryCatalogWarmed
        if (!alreadyWarm) warmCatalog()
        readUpdatePackage(
            recoverPublisher = { keyId ->
                // Only a previously warmed resolver may lag durable catalog state.
                alreadyWarm && warmCatalog()?.publishers?.any { key ->
                    key.keyId == keyId && publisherKeys.resolve(keyId)?.fingerprint == key.fingerprint &&
                        !publisherKeys.isRevokedPublisher(keyId, key.fingerprint)
                } == true
            },
            read = {
                // Only SourceInstallController may finish a provisional activation.
                if (extensionStore.recoveryPending()) null else {
                    installer.readVerifiedActive(SourceId(sourceId))?.takeUnless { extensionStore.recoveryPending() }
                }
            },
        )
    }
}

internal suspend inline fun readUpdatePackage(
    recoverPublisher: (String) -> Boolean,
    read: () -> VerifiedHxpPackage?,
): VerifiedHxpPackage? = try {
    currentCoroutineContext().ensureActive()
    try {
        read()
    } catch (failure: ExtensionInstallException) {
        val verification = failure.cause as? HxpVerificationException
        val keyId = verification?.missingPublisherKeyId
        if (failure.error != ExtensionInstallError.INSTALLED_PACKAGE_INVALID ||
            verification?.error != HxpVerificationError.UNKNOWN_PUBLISHER || keyId == null
        ) throw failure
        currentCoroutineContext().ensureActive()
        if (recoverPublisher(keyId)) {
            currentCoroutineContext().ensureActive()
            read()
        } else null
    }
} catch (_: org.tsuyomi.core.files.StorageException) {
    null
} catch (failure: ExtensionInstallException) {
    (failure.cause as? CancellationException)?.let { throw it }
    null
} catch (_: IllegalArgumentException) {
    null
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
    val handoverGeneration: String? = null,
    val resultCacheScope: String? = null,
    val updateReadAuthority: UpdateReadAuthority? = null,
    val durableOwner: String? = null,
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

    override suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult = try {
        checkCurrentSource(candidate, previousAnchor)
    } catch (_: UpdateAuthorityRetired) {
        currentCoroutineContext().ensureActive()
        UpdateProbeResult.Unavailable(candidate.identity, "source-authority-retired")
    }

    private class UpdateAuthorityRetired : CancellationException("Source update authority retired")

    private suspend fun checkCurrentSource(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult {
        val source = when (val status = runtime.sourceStatus(candidate.identity.sourceId)) {
            is UpdateSourceStatus.Ready -> status.source
            is UpdateSourceStatus.Unavailable -> return UpdateProbeResult.Unavailable(candidate.identity, status.reason)
        }
        if (source.lease.updateReadAuthority != candidate.readAuthority || candidate.readAuthority == null) throw UpdateAuthorityRetired()
        if (source.packageInfo.manifest.capabilities.updateCheck?.version != 2) {
            return UpdateProbeResult.Unavailable(candidate.identity, "updates-not-supported")
        }
        suspend fun admitAuthority() {
            currentCoroutineContext().ensureActive()
            if (runtime.currentSource(candidate.identity.sourceId)?.lease != source.lease) {
                throw UpdateAuthorityRetired()
            }
            currentCoroutineContext().ensureActive()
        }
        return try {
            Phase2SourceGateway.create(
                applicationContext,
                source.packageInfo,
                DirectActionTokenRegistry(),
            ).use { native ->
                admitAuthority()
                SourceExtensionClient.open(source.packageInfo, native, nativeReadLease = { operation, bookId, chapter ->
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
                SourceErrorCode.RATE_LIMITED,
                SourceErrorCode.EXTENSION_CANCELLED,
                -> SourceUpdateOutcome.UNAVAILABLE
                else -> SourceUpdateOutcome.FAILED
            }
            UpdateProbeResult.Checked(terminal(candidate, previousAnchor, source.lease, outcome, failure.code.reason()),
                publicationLease(candidate.identity, source.lease))
        } catch (failure: SourceProjectionException) {
            admitAuthority()
            if (failure.code == SourceFailureCodeV1.CANCELLED) {
                throw CancellationException("Source update check cancelled").apply { initCause(failure) }
            }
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
        requireNotNull(checked.updateReadAuthority), runtime::publish,
    ) {
        currentCoroutineContext().ensureActive()
        runtime.currentSource(identity.sourceId)?.lease == checked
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
