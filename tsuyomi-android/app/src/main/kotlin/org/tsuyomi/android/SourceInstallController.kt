/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.shared.librarydomain.SourceAvailability
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.SourceCredentialHandoverBinding
import org.tsuyomi.core.security.SourceCredentialHandoverKind
import org.tsuyomi.core.security.SourceCredentialTransferIntent
import org.tsuyomi.core.security.SourceCredentialTransferStep
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.sourcecontract.SourceId
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.feature.browse.BrowseCatalogAction
import org.tsuyomi.feature.browse.BrowseSessionChoice
import org.tsuyomi.feature.browse.BrowsePublisherIdentity
import org.tsuyomi.feature.browse.BrowseInstallFailure
import org.tsuyomi.feature.browse.BrowseResourceLimit
import org.tsuyomi.feature.browse.BrowseResourceLimitIncrease
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.feature.library.LibraryMirrorShortcut
import org.tsuyomi.source.extensionmanager.ExtensionInstallApproval
import org.tsuyomi.source.extensionmanager.ExtensionInstallException
import org.tsuyomi.source.extensionmanager.ExtensionInstallError
import org.tsuyomi.source.extensionmanager.ExtensionInstaller
import org.tsuyomi.source.extensionmanager.HxpArchiveVerifier
import org.tsuyomi.source.extensionmanager.HxpVerificationException
import org.tsuyomi.source.extensionmanager.InstalledExtensionStore
import org.tsuyomi.source.extensionmanager.OfficialRepositoryClient
import org.tsuyomi.source.extensionmanager.PackageTrustError
import org.tsuyomi.source.extensionmanager.PackageTrustException
import org.tsuyomi.source.extensionmanager.PublisherTrust
import org.tsuyomi.source.extensionmanager.PreparedExtensionInstall
import org.tsuyomi.source.extensionmanager.RemoteOperation
import org.tsuyomi.source.extensionmanager.RepositoryCatalog
import org.tsuyomi.source.extensionmanager.RepositoryCatalogError
import org.tsuyomi.source.extensionmanager.RepositoryCatalogException
import org.tsuyomi.source.extensionmanager.RepositoryFetchError
import org.tsuyomi.source.extensionmanager.RepositoryFetchException
import org.tsuyomi.source.extensionmanager.ResourceLimit
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** App-owned coordinator: the picker grants transient read access; only verified archives become durable. */
class SourceInstallController(
    private val context: Context,
    private val libraryRepository: RoomLibraryRepository,
    private val repositoryClient: OfficialRepositoryClient? = (context.applicationContext as TsuyomiApplication).officialRepository,
    private val subscriptions: org.tsuyomi.source.extensionmanager.RepositorySubscriptionRegistry =
        (context.applicationContext as TsuyomiApplication).repositorySubscriptions,
    private val packageTrust: org.tsuyomi.source.extensionmanager.PackageTrustRegistry =
        (context.applicationContext as TsuyomiApplication).packageTrust,
    private val preferencesDataStore: DataStore<Preferences> = (context.applicationContext as TsuyomiApplication).preferencesDataStore,
) {
    private val credentials = (context.applicationContext as? TsuyomiApplication)?.sourceCredentials ?: SourceCredentialStore(context)
    private val credentialStore = VerifiedBrowserSessionStore(credentials)
    private val stagingDirectory by lazy { File(context.cacheDir, "hxp-staging") }
    private val installerMutex = Mutex()
    private val mutationMutex = (context.applicationContext as TsuyomiApplication).extensionMutationMutex
    private val publisherKeys = org.tsuyomi.source.extensionmanager.CompositePublisherKeyResolver(
        listOf(OfficialRepositoryConfiguration.publisherKeys(repositoryClient), subscriptions.publisherKeys, packageTrust.publisherKeys),
    )
    private val store by lazy { (context.applicationContext as TsuyomiApplication).installedExtensions }
    private val installer by lazy {
        ExtensionInstaller(
            verifier = HxpArchiveVerifier(publisherKeys),
            store = store,
            stagingDirectory = stagingDirectory,
            packageExecutionTrust = packageTrust,
        )
    }

    private var selectedPackage: VerifiedHxpPackage? by mutableStateOf(null)
    var activePackage: VerifiedHxpPackage?
        get() = selectedPackage?.takeIf(::isCurrentInstallation)
        private set(value) { selectedPackage = value }
    private var prepared: PreparedExtensionInstall? = null
    private var preparedRepositoryInstall: BrowseCatalogAction.Install? = null
    private var preparedRepository: OfficialRepositoryClient? = null
    private var preparedPublisher: org.tsuyomi.source.extensionmanager.PublisherKey? = null
    private var preparedPublisherFromInput = false
    private var preparedInstaller: ExtensionInstaller? = null
    private var sessionChoice: BrowseSessionChoice? = null
    private var disclosedTransfer: DisclosedTransfer? = null

    private data class DisclosedTransfer(
        val binding: SourceCredentialHandoverBinding,
        val generation: String,
        val owner: String,
    )

    fun selectSessionChoice(choice: BrowseSessionChoice) {
        if (!installerMutex.isLocked && prepared != null &&
            (choice != BrowseSessionChoice.TRANSFER || disclosedTransfer != null)) sessionChoice = choice
    }
    private var pendingLocalArchive: File? = null
    // A foreground package can be usable before the management inventory is complete.
    internal var installedLoaded by mutableStateOf(false)
        private set
    var installedPackages: List<VerifiedHxpPackage> by mutableStateOf(emptyList())
        private set
    var unavailableSourceIds: List<String> by mutableStateOf(emptyList())
        private set
    var managementRevision: Long by mutableLongStateOf(0L)
        private set

    /** Main-facing projection only; disk and operation admission remain with their respective owners. */
    internal fun trustedInstalledPackage(sourceId: String): VerifiedHxpPackage? =
        (selectedPackage?.takeIf { it.manifest.sourceId.value == sourceId }
            ?: installedPackages.firstOrNull { it.manifest.sourceId.value == sourceId })?.takeIf(::isCurrentInstallation)

    internal fun isCurrentInstallation(pkg: VerifiedHxpPackage): Boolean = store.isCurrent(pkg) &&
        !transferPending(pkg.manifest.sourceId.value) && OfficialRepositoryConfiguration.isTrusted(pkg, publisherKeys, packageTrust)

    internal fun matchesCurrentArchiveFast(pkg: VerifiedHxpPackage): Boolean =
        !store.recoveryPending() && store.matchesCurrentArchive(pkg) && isCurrentInstallation(pkg)

    internal val trustedInstalledPackages: List<VerifiedHxpPackage>
        get() = installedPackages.filter(::isCurrentInstallation)

    var sourcePolicies: Map<String, SourceRemotePolicy> by mutableStateOf(emptyMap())
        private set
    var sourceOptionsWorking: Set<String> by mutableStateOf(emptySet())
        private set
    var sourceOptionsErrors: Set<String> by mutableStateOf(emptySet())
        private set
    internal val executableInstalledPackages: List<VerifiedHxpPackage>
        get() = installedPackages.filter { isSourceEnabled(it.manifest.sourceId.value) && isCurrentInstallation(it) }

    internal fun isSourceEnabled(sourceId: String): Boolean = sourcePolicies[sourceId]?.sourceEnabled == true

    internal suspend fun setSourceOption(sourceId: String, enabled: Boolean, favoritesPull: Boolean): SourceRemotePolicy? {
        if (sourceId in sourceOptionsWorking) return null
        val installed = installedPackages.singleOrNull { it.manifest.sourceId.value == sourceId } ?: return null
        if (favoritesPull && !installed.hasWebsiteFavorites) return null
        sourceOptionsWorking = sourceOptionsWorking + sourceId
        sourceOptionsErrors = sourceOptionsErrors - sourceId
        try {
            val saved = if (favoritesPull) libraryRepository.setFavoritesPullEnabled(sourceId, enabled)
                else libraryRepository.setSourceEnabled(sourceId, enabled)
            if (saved == null) sourceOptionsErrors = sourceOptionsErrors + sourceId
            else sourcePolicies = sourcePolicies + (sourceId to saved)
            return saved
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            sourceOptionsErrors = sourceOptionsErrors + sourceId
            return null
        } finally {
            sourceOptionsWorking = sourceOptionsWorking - sourceId
        }
    }
    internal val catalog = SourceCatalogController(context, repositoryClient, this, subscriptions)
    internal val mutationPending: Boolean
        get() = installerMutex.isLocked || prepared != null || pendingLocalArchive != null

    var state: BrowseUiState by mutableStateOf(BrowseUiState.Empty)
        private set

    /**
     * Selects one exact installed archive without installing, re-verifying its metadata in Room,
     * or borrowing a different source's foreground session.
     */
    suspend fun activateInstalledSource(
        sourceId: String,
        expectedPackageSha256: String? = null,
        commit: ((VerifiedHxpPackage) -> Boolean)? = null,
    ): VerifiedHxpPackage? {
        if (prepared != null || pendingLocalArchive != null || !installerMutex.tryLock()) return null
        try {
            mutationMutex.lock()
            try {
            if (prepared != null || pendingLocalArchive != null) return null
            val fastCandidate = if (expectedPackageSha256 == null && commit == null) trustedInstalledPackage(sourceId) else null
            val (policy, fastMatches, previousId) = coroutineScope {
                val policyDeferred = async { libraryRepository.sourceRemotePolicy(sourceId)?.takeIf { it.sourceEnabled } }
                val archiveDeferred = if (fastCandidate != null) {
                    async(Dispatchers.IO) { matchesCurrentArchiveFast(fastCandidate) }
                } else null
                val persistedDeferred = async { persistedActiveSourceId()?.value }
                Triple(policyDeferred.await(), archiveDeferred?.await() == true, persistedDeferred.await())
            }
            policy ?: return null
            val fastResident = fastCandidate?.takeIf { fastMatches }
            val restored = fastResident ?: run {
                recoverActivation(sourceId)
                try {
                    withContext(Dispatchers.IO) {
                        installer.readVerifiedActive(org.tsuyomi.shared.sourcecontract.SourceId(sourceId))
                    }
                } catch (_: ExtensionInstallException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }?.takeIf(::isCurrentInstallation)
            } ?: return null
            if (expectedPackageSha256 != null && restored.packageSha256 != expectedPackageSha256) return null
            val activeName = restored.manifest.sourceId.value
            val caller = currentCoroutineContext()
            return withContext(NonCancellable) {
                try {
                    caller.ensureActive()
                    if (previousId != activeName) {
                        persistActiveSource(activeName)
                        caller.ensureActive()
                    }
                    if (!isCurrentInstallation(restored) ||
                        commit?.invoke(restored) == false) {
                        if (previousId != activeName) persistActiveSource(previousId)
                        null
                    } else {
                        // No suspension between session commit and observable package publication.
                        if (sourceId !in sourcePolicies) sourcePolicies = sourcePolicies + (sourceId to policy)
                        activePackage = restored
                        showInstalled(restored)
                        restored
                    }
                } catch (error: Throwable) {
                    if (previousId != activeName) persistActiveSource(previousId)
                    throw error
                }
            }
            } finally {
                mutationMutex.unlock()
            }
        } finally {
            installerMutex.unlock()
        }
    }

    /** Resolves a trusted installed archive without changing the foreground source selection. */
    internal suspend fun resolveInstalledSource(sourceId: String): VerifiedHxpPackage? {
        if (prepared != null || pendingLocalArchive != null) return null
        // Borrow the cold step's mutation fence only for a different, already published
        // source. The step cannot unlock until this read finishes. Anything requiring
        // recovery or a new resident must go through normal exclusive admission below.
        startupRead.withLock {
            val peer = processingSource
            val target = selectedPackage
            if (peer != null && peer.value != sourceId && target?.manifest?.sourceId?.value == sourceId &&
                prepared == null && pendingLocalArchive == null) {
                withContext(Dispatchers.IO) {
                    if (store.recoveryPending() || transferPending(sourceId)) return@withContext null
                    refreshPublisherKeys()
                    target.takeIf { store.matchesCurrentArchive(it) && isCurrentInstallation(it) }
                }?.let { return it }
            }
        }
        return mutationMutex.withLock {
            if (prepared != null || pendingLocalArchive != null) return@withLock null
            recoverActivation(sourceId)
            withContext(Dispatchers.IO) { readTrusted(sourceId) }
        }
    }

    private fun readTrusted(sourceId: String): VerifiedHxpPackage? = try {
        installer.readVerifiedActive(SourceId(sourceId))?.takeIf(::isCurrentInstallation)
    } catch (_: ExtensionInstallException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    internal fun dismissRepositoryApproval() {
        if (preparedRepositoryInstall != null) dismissApproval()
    }

    internal suspend fun trustedInstalledSources(): List<VerifiedHxpPackage> {
        // Join cold restoration. A later discovery must still see another controller's installs
        // and validate the actual active files, without changing this controller's selection.
        if (!installedLoaded && prepared == null && pendingLocalArchive == null) {
            val before = managementRevision
            restoreInstalled()
            // Pending transfers remain retryable, but a finished scan still has valid peers.
            if (!installedLoaded && managementRevision == before) return emptyList()
            if (managementRevision == managementEpoch.get()) {
                return trustedInstalledPackages.sortedBy { it.manifest.sourceId.value }
            }
        }
        return withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                recoverActivation().mapNotNull { readTrusted(it.value) }
            }
        }
    }

    suspend fun installedRemoteLibraryRoots(): List<LibraryMirrorShortcut> =
        trustedInstalledSources().filter { it.hasWebsiteFavorites }.map { installed ->
            LibraryMirrorShortcut(
                sourceId = installed.manifest.sourceId.value,
                targetId = null,
                label = installed.manifest.displayName,
                count = null,
                frozen = false,
                icon = SourceIconCache.iconFor(installed),
            )
        }

    private val restoration = Mutex()

    suspend fun restoreInstalled() {
        if (installedLoaded) return
        restoration.withLock {
            if (!installedLoaded) withContext(NonCancellable) {
                // Once started, recovery is owned by the installer, not its first observer.
                loadInstalledPackages(startup = true)
            }
        }
    }

    suspend fun refreshInstalled() {
        if (prepared != null || pendingLocalArchive != null || !installerMutex.tryLock()) return
        try {
            mutationMutex.withLock {
                if (prepared != null || pendingLocalArchive != null) return@withLock
                loadInstalledPackages()
            }
        } finally {
            installerMutex.unlock()
        }
    }

    /** Availability is fenced before archive removal so background commits reject stale leases. */
    internal suspend fun uninstall(sourceId: String, expectedManagementRevision: Long, onRemoved: suspend () -> Unit = {}): Boolean {
        if (prepared != null || pendingLocalArchive != null || !installerMutex.tryLock()) return false
        var removed = false
        var completionFinished = false
        try {
            mutationMutex.lock()
            try {
            if (prepared != null || pendingLocalArchive != null) return false
            val id = org.tsuyomi.shared.sourcecontract.SourceId(sourceId)
            if (withContext(Dispatchers.IO) { transferPending(sourceId) }) return false
            if (expectedManagementRevision != managementRevision || managementRevision != managementEpoch.get()) {
                return rejectStaleUninstall(id.value)
            }
            val projected = installedPackages.singleOrNull { it.manifest.sourceId == id }
            val unavailable = sourceId in unavailableSourceIds
            if (projected == null && !unavailable) return rejectStaleUninstall(id.value)
            return withContext(NonCancellable) {
                if (withContext(Dispatchers.IO) { id !in store.installedSourceIds() }) {
                    return@withContext rejectStaleUninstall(id.value)
                }
                val current = withContext(Dispatchers.IO) {
                    try {
                        installer.readVerifiedActive(id)
                    } catch (_: ExtensionInstallException) {
                        null
                    } catch (_: IllegalArgumentException) {
                        null
                    }?.takeIf { OfficialRepositoryConfiguration.isTrusted(it, publisherKeys, packageTrust) }
                }
                if (unavailable) {
                    if (current != null) return@withContext rejectStaleUninstall(id.value)
                    withContext(Dispatchers.IO) { packageTrust.requireRetainedIdentityForRemoval(id) }
                } else {
                    if (projected == null || current == null || current.packageSha256 != projected.packageSha256 ||
                        current.effectiveGrantFingerprint != projected.effectiveGrantFingerprint) return@withContext rejectStaleUninstall(id.value)
                    if (current.publisherTrust != PublisherTrust.LOCAL_UNSIGNED) {
                        withContext(Dispatchers.IO) {
                            packageTrust.pinInstalled(current,
                                requireNotNull(publisherKeys.resolve(requireNotNull(current.manifest.publisherKeyId))))
                        }
                    }
                    withContext(Dispatchers.IO) { rememberCompatibleContent(current) }
                }
                val previous = libraryRepository.sourceAvailability(sourceId)
                markSourceUnavailable(sourceId)
                try {
                    withContext(Dispatchers.IO) {
                        check(store.remove(id)) { "Installed archive could not be removed" }
                        val cleanupOrigins = SourceGatewayFactory.retainedSessionOrigins(context, sourceId) +
                            current?.manifest?.capabilities?.cookies?.origins.orEmpty()
                        credentials.clearCorruptHandoverIfNeeded(sourceId, cleanupOrigins)
                    }
                } catch (error: Exception) {
                    if (previous != null) libraryRepository.setSourceAvailability(
                        sourceId, previous.verifiedVersion, previous.available, previous.generation + 2L,
                    )
                    throw error
                }
                removed = true
                publishManagement(
                    installedPackages.filterNot { it.manifest.sourceId == id },
                    unavailableSourceIds - sourceId,
                )
                val removedSelected = selectedPackage?.manifest?.sourceId == id
                if (removedSelected) selectedPackage = null
                try {
                    if (removedSelected) persistActiveSource(null)
                    catalog.onInstalledPackagesChanged()
                    resetToInstalledOrEmpty()
                } finally {
                    onRemoved()
                    completionFinished = true
                }
                true
            }
        } catch (cancelled: CancellationException) {
            if (removed && !completionFinished) {
                state = BrowseUiState.Failure(BrowseInstallFailure.INSTALL, removedSourceId = sourceId)
            }
            throw cancelled
        } catch (_: Exception) {
            if (removed) {
                state = BrowseUiState.Failure(BrowseInstallFailure.INSTALL, removedSourceId = sourceId)
            } else resetToFailure(BrowseInstallFailure.INSTALL)
            return removed
            } finally {
                mutationMutex.unlock()
            }
        } finally {
            installerMutex.unlock()
        }
    }

    private fun rejectStaleUninstall(sourceId: String): Boolean {
        state = BrowseUiState.Failure(BrowseInstallFailure.EXPIRED_APPROVAL, staleUninstallSourceId = sourceId)
        return false
    }

    internal suspend fun refreshRepositoryCatalog(client: OfficialRepositoryClient? = repositoryClient): RepositoryCatalog? {
        if (client == null) return null
        if (prepared != null || pendingLocalArchive != null || !installerMutex.tryLock()) return null
        try {
            return mutationMutex.withLock {
                if (prepared != null || pendingLocalArchive != null) return@withLock null
                withContext(NonCancellable) {
                    val accepted = withContext(Dispatchers.IO) { client.refresh() }
                    loadInstalledPackages()
                    accepted
                }
            }
        } finally {
            installerMutex.unlock()
        }
    }

    internal suspend fun <T> withRepositoryMutation(block: suspend () -> T): T {
        check(prepared == null && pendingLocalArchive == null && installerMutex.tryLock()) { "Installation is pending" }
        try {
            return mutationMutex.withLock {
                check(prepared == null && pendingLocalArchive == null) { "Installation is pending" }
                withContext(NonCancellable) { block() }
            }
        } finally {
            installerMutex.unlock()
        }
    }

    suspend fun prepare(uri: Uri, resolver: ContentResolver) {
        prepareCandidate(uri.lastPathSegment?.takeLast(96)?.ifBlank { "extension.hxp" } ?: "extension.hxp", null) {
            val staged = copyToBoundedStaging(uri, resolver)
            try {
                installer.prepare(staged)
            } catch (error: HxpVerificationException) {
                if (error.error != org.tsuyomi.source.extensionmanager.HxpVerificationError.UNKNOWN_PUBLISHER) throw error
                val identity = packageTrust.inspectLocalArchive(staged, HxpArchiveVerifier(publisherKeys))
                pendingLocalArchive = staged
                throw LocalPublisherKeyNeeded(identity.keyId)
            } finally {
                if (pendingLocalArchive != staged) staged.delete()
            }
        }
    }

    internal fun rejectUnavailableRepositoryInstall(action: BrowseCatalogAction.Install) {
        if (!mutationPending) resetToFailure(BrowseInstallFailure.REPOSITORY, action)
    }

    internal suspend fun prepareRepository(
        action: BrowseCatalogAction.Install,
        client: OfficialRepositoryClient,
    ) {
        prepareCandidate(action.sourceId, action) { client.prepare(action.sourceId, installer) }
        if (prepared != null && preparedRepositoryInstall == action) preparedRepository = client
    }

    suspend fun providePublisherKey(rawBase64: String) {
        val archive = pendingLocalArchive ?: return
        val keyId = (state as? BrowseUiState.PublisherKeyRequired)?.keyId ?: return
        pendingLocalArchive = null
        prepareCandidate(archive.name, null) {
            try {
                val verified = packageTrust.verifyUserAddedArchive(archive, keyId, rawBase64, publisherKeys)
                preparedPublisher = verified.publisher
                preparedPublisherFromInput = true
                val ephemeral = object : org.tsuyomi.source.extensionmanager.PublisherKeyResolver {
                    override fun resolve(keyId: String) = verified.publisher.takeIf { it.keyId == keyId }
                    override fun isRevokedFingerprint(fingerprint: String) = false
                    override fun isRevokedPackage(packageSha256: String) = false
                }
                val localInstaller = ExtensionInstaller(
                    HxpArchiveVerifier(org.tsuyomi.source.extensionmanager.CompositePublisherKeyResolver(listOf(publisherKeys, ephemeral))),
                    store, stagingDirectory, packageExecutionTrust = packageTrust,
                )
                preparedInstaller = localInstaller
                localInstaller.prepare(archive)
            } finally {
                archive.delete()
            }
        }
    }

    private class LocalPublisherKeyNeeded(val keyId: String) : Exception()

    private suspend fun prepareCandidate(
        name: String,
        repositoryInstall: BrowseCatalogAction.Install?,
        load: () -> PreparedExtensionInstall,
    ) {
        if (!installedLoaded) restoreInstalled()
        if (!installerMutex.tryLock()) return
        try {
            mutationMutex.lock()
            try {
            recoverJournal()
            withContext(Dispatchers.IO) { refreshPublisherKeys() }
            clearPreparedState()
            state = BrowseUiState.Preparing(name)
            val result = withContext(Dispatchers.IO) { load() }
            val needsSessionChoice = result.requiresPublisherTransition || result.isLegacyMigration
            val origins = withContext(Dispatchers.IO) {
                val source = result.candidate.manifest.sourceId.value
                if (transferPending(source)) return@withContext null
                if (needsSessionChoice) disclosedTransfer = disclosedTransfer(result)
                val old = disclosedTransfer?.binding
                if (old == null) activationOrigins(result) else
                    (old.origins + SourceGatewayFactory.handoverBinding(result.candidate).origins).sorted().map(::HttpsOrigin)
            } ?: return resetToFailure(BrowseInstallFailure.STORAGE, repositoryInstall)
            if (preparedPublisher == null) {
                preparedPublisher = result.candidate.manifest.publisherKeyId?.let(publisherKeys::resolve)
            }
            prepared = result
            preparedRepositoryInstall = repositoryInstall
            state = BrowseUiState.Approval(
                sourceName = result.candidate.manifest.displayName,
                sourceId = result.candidate.manifest.sourceId.value,
                version = result.candidate.manifest.version.original,
                publisherFingerprint = result.candidate.publisherFingerprint,
                capabilities = result.addedCapabilities,
                changedOperationScopes = result.changedOperationScopes,
                policyChanged = result.policyChanged,
                resourceLimitIncreases = result.resourceLimitIncreases.map { increase ->
                    BrowseResourceLimitIncrease(
                        limit = increase.limit.toBrowseResourceLimit(),
                        activeValue = increase.activeValue,
                        candidateValue = increase.candidateValue,
                    )
                },
                isDowngrade = result.isDowngrade,
                isLegacyMigration = result.isLegacyMigration,
                requiresNonOfficialConsent = preparedPublisher?.trust == PublisherTrust.USER_ADDED,
                packageSha256 = result.candidate.packageSha256,
                publisherIdentity = if (result.candidate.publisherTrust == PublisherTrust.LOCAL_UNSIGNED) {
                    BrowsePublisherIdentity.LOCAL_UNSIGNED
                } else {
                    BrowsePublisherIdentity.SIGNED
                },
                requiresUnsignedIdentityTransition = result.candidate.publisherTrust == PublisherTrust.LOCAL_UNSIGNED &&
                    result.requiresPublisherTransition,
                requiresSignedIdentityTransition = result.candidate.publisherTrust != PublisherTrust.LOCAL_UNSIGNED &&
                    result.requiresPublisherTransition && !result.isLegacyMigration,
                requiresSessionChoice = needsSessionChoice,
                canTransferSession = disclosedTransfer != null,
                previousSessionPublisher = disclosedTransfer?.binding?.publisherSha256,
                sessionScope = origins.joinToString { it.canonical }.ifEmpty { result.candidate.manifest.sourceId.value },
            )
        } catch (cancelled: CancellationException) {
            clearPreparedState()
            resetToInstalledOrEmpty()
            throw cancelled
        } catch (needed: LocalPublisherKeyNeeded) {
            state = BrowseUiState.PublisherKeyRequired(needed.keyId)
        } catch (error: RepositoryCatalogException) {
            resetToFailure(repositoryFailure(error), repositoryInstall)
        } catch (_: HxpVerificationException) {
            resetToFailure(BrowseInstallFailure.VERIFICATION, repositoryInstall)
        } catch (error: ExtensionInstallException) {
            resetToFailure(extensionFailure(error), repositoryInstall)
        } catch (error: PackageTrustException) {
            resetToFailure(packageTrustFailure(error), repositoryInstall)
        } catch (_: Exception) {
            resetToFailure(
                if (repositoryInstall != null) BrowseInstallFailure.REPOSITORY else BrowseInstallFailure.FILE_ACCESS,
                repositoryInstall,
            )
            } finally {
                mutationMutex.unlock()
            }
        } finally {
            installerMutex.unlock()
        }
    }

    suspend fun approve(
        allowDowngrade: Boolean,
        allowLegacyMigration: Boolean = false,
        allowNonOfficial: Boolean = false,
        expectedPackageSha256: String? = null,
        allowUnsignedRisk: Boolean = false,
        allowUnsignedIdentityTransition: Boolean = false,
    ) {
        if (!installerMutex.tryLock()) return
        try {
            mutationMutex.lock()
            try {
            val candidate = prepared ?: return
            val repositoryInstall = preparedRepositoryInstall
            if (expectedPackageSha256 != null && expectedPackageSha256 != candidate.candidate.packageSha256) {
                return resetToFailure(BrowseInstallFailure.EXPIRED_APPROVAL, repositoryInstall)
            }
            val unsigned = candidate.candidate.publisherTrust == PublisherTrust.LOCAL_UNSIGNED
            val publisher = preparedPublisher
            if (!unsigned && publisher == null) return resetToFailure(BrowseInstallFailure.VERIFICATION, repositoryInstall)
            if (candidate.isDowngrade && !allowDowngrade || candidate.isLegacyMigration && !allowLegacyMigration) return
            if (!unsigned && candidate.requiresPublisherTransition && !allowLegacyMigration) return
            if (unsigned && (!allowUnsignedRisk || candidate.requiresPublisherTransition && !allowUnsignedIdentityTransition)) return
            if ((candidate.requiresPublisherTransition || candidate.isLegacyMigration) && sessionChoice == null) return
            if (publisher?.trust == PublisherTrust.USER_ADDED && !allowNonOfficial) return
            val repository = preparedRepository
            if (repositoryInstall != null && (
                repository == null || !catalog.isCurrentInstallable(repositoryInstall, repository)
            )) {
                return resetToFailure(BrowseInstallFailure.REPOSITORY, repositoryInstall)
            }
            withContext(NonCancellable) {
                val next = candidate.candidate
                val source = next.manifest.sourceId.value
                val transferring = sessionChoice == BrowseSessionChoice.TRANSFER
                val committed = credentials.withMutation {
                    withContext(Dispatchers.Main.immediate) {
                        state = BrowseUiState.Preparing(next.manifest.displayName)
                        managementRevision = managementEpoch.incrementAndGet()
                    }
                    val activation = preparedInstaller ?: installer
                    withContext(Dispatchers.IO) { activation.beginActivation(candidate, snapshotActivationState(candidate)) }
                    val committedPackage = try {
                        val activated = withContext(Dispatchers.IO) {
                            if (transferring) {
                                val disclosed = checkNotNull(disclosedTransfer)
                                if (disclosedTransfer(candidate) != disclosed)
                                    throw ExtensionInstallException(ExtensionInstallError.APPROVAL_MISMATCH)
                                candidate.active?.let(::rememberCompatibleContent)
                                // The binding and owner are from the disclosure, not from the package about to be installed.
                                if (credentials.prepareSignerTransfer(disclosed.binding, SourceGatewayFactory.handoverBinding(next),
                                        disclosed.generation, next.packageSha256, disclosed.owner) == null)
                                    throw ExtensionInstallException(ExtensionInstallError.APPROVAL_MISMATCH)
                            } else {
                                candidate.active?.let(::rememberCompatibleContent)
                            }
                            preparedRepository?.validatePreparedRepositoryInstall(candidate)
                            if (unsigned) {
                                check(repositoryInstall == null && preparedRepository == null)
                                packageTrust.approveLocalUnsigned(candidate, allowUnsignedIdentityTransition)
                            } else {
                                packageTrust.approve(candidate, requireNotNull(publisher),
                                    retainPublisherKey = preparedPublisherFromInput, allowPublisherTransition = allowLegacyMigration)
                            }
                            activation.activate(candidate, ExtensionInstallApproval.approve(candidate, allowDowngrade, allowLegacyMigration))
                            if (!transferring) applySessionChoice(candidate, sessionChoice)
                            checkNotNull(installer.readVerifiedActive(next.manifest.sourceId)).also {
                                check(it.packageSha256 == next.packageSha256 && it.publisherTrust == next.publisherTrust &&
                                    it.publisherIdentity == next.publisherIdentity)
                            }
                        }
                        persistActiveSource(source)
                        withContext(Dispatchers.IO) { activation.finishActivation() }
                        activated
                    } catch (error: Throwable) {
                        withContext(Dispatchers.IO) { activation.recoverActivation(::restoreActivationState) }
                        throw error
                    }
                    // Journal clearance is the only commit. Management is reconstructible from
                    // the committed archive; a failed Room projection must never roll it back.
                    installedLoaded = false
                    if (transferring) {
                        withdrawManagement(source)
                    } else try {
                        synchronizeVerifiedPackage(committedPackage)
                    } catch (error: Throwable) {
                        withdrawManagement(source)
                        throw error
                    }
                    committedPackage
                }
                // Keep the destination out of management until its authenticated migration completes.
                if (transferring) {
                    withContext(Dispatchers.IO) {
                        val intent = checkNotNull(credentials.pendingSignerTransfer(source))
                        resumeSignerTransfer(next.manifest.sourceId, intent)
                    }
                    synchronizeVerifiedPackage(committed)
                }
                activePackage = committed
                publishManagement((installedPackages.filterNot { it.manifest.sourceId.value == source } + committed)
                    .sortedBy { it.manifest.displayName }, unavailableSourceIds - source)
                installedLoaded = true
                clearPreparedState()
                catalog.onInstalledPackagesChanged()
                showInstalled(committed)
            }
        } catch (cancelled: CancellationException) {
            clearPreparedState()
            resetToInstalledOrEmpty()
            installedLoaded = false
            throw cancelled
        } catch (error: RepositoryCatalogException) {
            resetToFailure(repositoryFailure(error), preparedRepositoryInstall)
        } catch (error: ExtensionInstallException) {
            resetToFailure(extensionFailure(error), preparedRepositoryInstall)
        } catch (_: HxpVerificationException) {
            resetToFailure(BrowseInstallFailure.VERIFICATION, preparedRepositoryInstall)
        } catch (error: PackageTrustException) {
            resetToFailure(packageTrustFailure(error), preparedRepositoryInstall)
        } catch (_: Exception) {
            resetToFailure(
                if (preparedRepositoryInstall != null) BrowseInstallFailure.REPOSITORY else BrowseInstallFailure.INSTALL,
                preparedRepositoryInstall,
            )
            } finally {
                mutationMutex.unlock()
            }
        } finally {
            installerMutex.unlock()
        }
    }

    private val startupRead = Mutex()
    private var processingSource: SourceId? = null

    // Explicit refresh already owns mutationMutex. Only cold per-source work permits
    // a concurrent exact read; neither discovery nor final publication shares the fence.
    private suspend inline fun <T> restoreStep(startup: Boolean, source: SourceId? = null, action: () -> T): T {
        if (!startup) return action()
        if (source == null) return mutationMutex.withLock { action() }
        startupRead.withLock {
            mutationMutex.lock()
            processingSource = source
        }
        try {
            return action()
        } finally {
            // Startup runs non-cancellably. Drain the read before letting any writer in.
            startupRead.withLock {
                processingSource = null
                mutationMutex.unlock()
            }
        }
    }

    private suspend fun loadInstalledPackages(startup: Boolean = false) {
        val initialState = state
        val (sourceIds, previousId, revision) = restoreStep(startup) {
            if (startup && (installedLoaded || prepared != null || pendingLocalArchive != null)) return
            val ids = recoverActivation(resumeTransfers = false)
            libraryRepository.markMissingSourcesUnavailable(ids.map { it.value })
            Triple(ids, persistedActiveSourceId() ?: activePackage?.manifest?.sourceId, managementEpoch.get())
        }
        val packages = mutableListOf<VerifiedHxpPackage>()
        val unavailable = mutableListOf<String>()
        var pending = false
        for (sourceId in sourceIds.sortedBy { it != previousId }) {
            var publishedTarget = false
            restoreStep(startup, sourceId) {
                if (managementEpoch.get() != revision) return@restoreStep
                val restored = withContext(Dispatchers.IO) {
                    resumePendingTransfer(sourceId) ?: if (transferPending(sourceId.value)) null else readTrusted(sourceId.value)
                }
                when {
                    transferPending(sourceId.value) -> pending = true
                    restored == null -> {
                        unavailable += sourceId.value
                        markSourceUnavailable(sourceId.value)
                    }
                    else -> {
                        try {
                            synchronizeVerifiedPackage(restored)
                        } catch (error: android.database.sqlite.SQLiteException) {
                            if (!startup) throw error
                            // Keep any already admitted foreground package usable. A failed
                            // scan is retryable and cannot claim to have a complete inventory.
                            if (state === initialState || state !is BrowseUiState.Failure) {
                                resetToFailure(BrowseInstallFailure.STORAGE, inventory = true)
                            }
                            return
                        }
                        packages += restored
                        // Only the requested source, never a speculative fallback. Explicit selection
                        // can run between steps; a partial result is not a management revision.
                        if (startup && sourceId == previousId && sourceIds.size > 1 &&
                            state === initialState && persistedActiveSourceId() == sourceId &&
                            managementEpoch.get() == revision && isCurrentInstallation(restored)) {
                            activePackage = restored
                            publishedTarget = true
                        }
                    }
                }
            }
            // Give foreground admission a turn outside the shared publication lock.
            if (publishedTarget) kotlinx.coroutines.yield()
        }
        val superseded = restoreStep(startup) {
            if (managementEpoch.get() != revision) return@restoreStep true
            // An explicit selection can win while the scan was between sources. Never publish
            // the old preference over it. Fallback order is storage ID order, not label order.
            val persisted = persistedActiveSourceId()
            // Resident identity can retire even on a byte-identical rewrite without an
            // installer management event. Rebuild rather than publishing the retired scan.
            if (packages.any { !isCurrentInstallation(it) }) {
                if (startup) return@restoreStep true
                installedLoaded = false
                resetToFailure(BrowseInstallFailure.VERIFICATION)
                return@restoreStep false
            }
            val selected = packages.firstOrNull { it.manifest.sourceId == persisted } ?: packages.firstOrNull()
            if (persisted?.value?.let(::transferPending) != true && persisted != selected?.manifest?.sourceId) {
                persistActiveSource(selected?.manifest?.sourceId?.value)
            }
            publishManagement(packages.sortedBy { it.manifest.displayName }, unavailable.sorted())
            activePackage = selected
            installedLoaded = !pending
            catalog.onInstalledPackagesChanged()
            if (startup && state !== initialState && state is BrowseUiState.Failure) return@restoreStep false
            when {
                pending -> resetToFailure(BrowseInstallFailure.STORAGE, inventory = true)
                unavailable.isNotEmpty() -> resetToFailure(BrowseInstallFailure.VERIFICATION)
                else -> resetToInstalledOrEmpty()
            }
            false
        }
        if (superseded) mutationMutex.withLock {
            if (!installedLoaded && prepared == null && pendingLocalArchive == null) loadInstalledPackages()
        }
    }

    private fun publishManagement(packages: List<VerifiedHxpPackage>, unavailable: List<String>) {
        installedPackages = packages
        unavailableSourceIds = unavailable
        managementRevision = managementEpoch.incrementAndGet()
    }

    private suspend fun persistedActiveSourceId(): org.tsuyomi.shared.sourcecontract.SourceId? =
        preferencesDataStore.data.first()[ActiveSourceIdKey]
            ?.let { runCatching { org.tsuyomi.shared.sourcecontract.SourceId(it) }.getOrNull() }

    private suspend fun persistActiveSource(sourceId: String?) {
        preferencesDataStore.edit { preferences ->
            if (sourceId == null) {
                preferences.remove(ActiveSourceIdKey)
            } else {
                preferences[ActiveSourceIdKey] = sourceId
            }
        }
    }


    fun dismissApproval() {
        if (installerMutex.isLocked) return
        clearPreparedState()
        resetToInstalledOrEmpty()
    }

    fun dismissFailure() {
        if (installerMutex.isLocked) return
        resetToInstalledOrEmpty()
    }
    suspend fun remotePolicy(): SourceRemotePolicy? {
        val packageInfo = activePackage ?: return null
        val sourceId = packageInfo.manifest.sourceId.value
        val policy = libraryRepository.sourceRemotePolicy(sourceId) ?: return null
        return policy
    }

    fun remoteAddCredentialReady(): Boolean {
        val packageInfo = activePackage ?: return false
        val addPolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.ADD] ?: return false
        return runCatching {
            credentialStore.getSnapshot(SourceCredentialPartition(packageInfo.manifest.sourceId.value, addPolicy.origin)) != null
        }.getOrDefault(false)
    }
    internal fun remoteCapabilitySetFingerprint(packageInfo: VerifiedHxpPackage): String =
        installer.remoteCapabilitySetFingerprint(packageInfo)



    private fun resetToFailure(
        reason: BrowseInstallFailure,
        repositoryInstall: BrowseCatalogAction.Install? = null,
        inventory: Boolean = false,
    ) {
        clearPreparedState()
        state = BrowseUiState.Failure(reason, repositoryInstall, inventory = inventory)
    }

    private fun clearPreparedState() {
        prepared?.let(packageTrust::cancelApproval)
        sessionChoice = null
        disclosedTransfer = null
        prepared = null
        preparedRepositoryInstall = null
        preparedRepository = null
        preparedPublisher = null
        preparedPublisherFromInput = false
        preparedInstaller = null
        pendingLocalArchive?.delete()
        pendingLocalArchive = null
    }

    private fun repositoryFailure(error: RepositoryCatalogException): BrowseInstallFailure = when (error.error) {
        RepositoryCatalogError.STORAGE_UNAVAILABLE -> BrowseInstallFailure.STORAGE
        RepositoryCatalogError.PACKAGE_DOWNLOAD_INVALID -> fetchFailure(error.cause as? RepositoryFetchException)
            ?: BrowseInstallFailure.VERIFICATION
        RepositoryCatalogError.CATALOG_UNAVAILABLE -> fetchFailure(error.cause as? RepositoryFetchException)
            ?: BrowseInstallFailure.REPOSITORY
        RepositoryCatalogError.INVALID_CATALOG,
        RepositoryCatalogError.INVALID_SIGNATURE,
        RepositoryCatalogError.ROLLBACK_REJECTED,
        RepositoryCatalogError.EQUIVOCATION_REJECTED,
        -> BrowseInstallFailure.VERIFICATION
        RepositoryCatalogError.CATALOG_EXPIRED,
        RepositoryCatalogError.PACKAGE_NOT_FOUND,
        RepositoryCatalogError.PUBLISHER_REVOKED,
        RepositoryCatalogError.PACKAGE_REVOKED,
        RepositoryCatalogError.PACKAGE_BINDING_MISMATCH,
        RepositoryCatalogError.PREPARED_INSTALL_INVALID,
        -> BrowseInstallFailure.REPOSITORY
    }

    private fun fetchFailure(error: RepositoryFetchException?): BrowseInstallFailure? = when (error?.error) {
        RepositoryFetchError.NETWORK -> BrowseInstallFailure.DOWNLOAD_NETWORK
        RepositoryFetchError.TIMEOUT -> BrowseInstallFailure.DOWNLOAD_TIMEOUT
        RepositoryFetchError.HTTP_STATUS -> BrowseInstallFailure.DOWNLOAD_SERVER
        RepositoryFetchError.CANCELLED -> BrowseInstallFailure.DOWNLOAD_CANCELLED
        RepositoryFetchError.INVALID_REDIRECT,
        RepositoryFetchError.REDIRECT_LIMIT,
        RepositoryFetchError.RESPONSE_TOO_LARGE,
        -> BrowseInstallFailure.VERIFICATION
        null -> null
    }

    private fun extensionFailure(error: ExtensionInstallException): BrowseInstallFailure = when (error.error) {
        ExtensionInstallError.KEY_ROTATION_NOT_AUTHORIZED -> BrowseInstallFailure.IDENTITY_CONFLICT
        ExtensionInstallError.STORAGE_UNAVAILABLE -> BrowseInstallFailure.STORAGE
        ExtensionInstallError.APPROVAL_MISMATCH -> BrowseInstallFailure.EXPIRED_APPROVAL
        ExtensionInstallError.REPOSITORY_BINDING_MISMATCH,
        ExtensionInstallError.REPOSITORY_ACTIVE_UNVERIFIABLE,
        ExtensionInstallError.CANDIDATE_RECHECK_FAILED,
        ExtensionInstallError.INSTALLED_PACKAGE_INVALID,
        -> BrowseInstallFailure.VERIFICATION
        else -> BrowseInstallFailure.INSTALL
    }

    private fun packageTrustFailure(error: PackageTrustException): BrowseInstallFailure = when (error.error) {
        PackageTrustError.SOURCE_IDENTITY_CONFLICT,
        PackageTrustError.PUBLISHER_TRANSITION_REQUIRES_CONFIRMATION,
        -> BrowseInstallFailure.IDENTITY_CONFLICT
        PackageTrustError.STORAGE_UNAVAILABLE -> BrowseInstallFailure.STORAGE
        PackageTrustError.INVALID_PUBLIC_KEY,
        PackageTrustError.PUBLISHER_KEY_CONFLICT,
        PackageTrustError.INVALID_STATE,
        PackageTrustError.LOCAL_FILE_REQUIRED,
        -> BrowseInstallFailure.VERIFICATION
    }

    private fun resetToInstalledOrEmpty() {
        activePackage?.let(::showInstalled) ?: run { state = BrowseUiState.Empty }
    }

    private fun showInstalled(packageInfo: VerifiedHxpPackage) {
        state = BrowseUiState.Installed(
            sourceName = packageInfo.manifest.displayName,
            version = packageInfo.manifest.version.original,
            publisherIdentity = if (packageInfo.publisherTrust == PublisherTrust.LOCAL_UNSIGNED) {
                BrowsePublisherIdentity.LOCAL_UNSIGNED
            } else {
                BrowsePublisherIdentity.SIGNED
            },
        )
    }

    private suspend fun markSourceUnavailable(sourceId: String) {
        val current = libraryRepository.sourceAvailability(sourceId)
        libraryRepository.setSourceAvailability(
            sourceId = sourceId,
            version = current?.verifiedVersion,
            available = false,
            generation = (current?.generation ?: 0L) + 1L,
        )
    }

    private suspend fun withdrawManagement(source: String) = withContext(Dispatchers.Main.immediate) {
        sourcePolicies = sourcePolicies - source
        publishManagement(installedPackages.filterNot { it.manifest.sourceId.value == source }, unavailableSourceIds)
    }

    private suspend fun synchronizeVerifiedPackage(packageInfo: VerifiedHxpPackage, admitOwner: Boolean = true) {
        val sourceId = packageInfo.manifest.sourceId.value
        val currentAvailability = libraryRepository.sourceAvailability(sourceId)
        val generation = (currentAvailability?.generation ?: 0L) + 1L
        val capabilityFingerprint = packageInfo.effectiveGrantFingerprint ?: installer.remoteCapabilitySetFingerprint(packageInfo)
        val policyIdentity = packageInfo.publisherFingerprint ?: "local-unsigned:${packageInfo.packageSha256}"
        val readPolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.READ]
        val policy = SourceRemotePolicy(
            sourceId = sourceId,
            trustedPublisherFingerprint = policyIdentity,
            capabilitySetFingerprint = capabilityFingerprint,
            approvedOrigin = packageInfo.sourcePolicy?.favorites?.read?.destination?.origin?.canonical ?: readPolicy?.origin?.canonical.orEmpty(),
        )
        if (admitOwner) withContext(Dispatchers.IO) {
            if (SourceGatewayFactory.canUseOwner(context, packageInfo)) SourceGatewayFactory.rememberSessionOwner(context, packageInfo)
        }
        // This transaction merges the current option values/revisions and commits both rows
        // together. A failed availability write cannot leave just the new publisher visible.
        libraryRepository.restoreSourceActivationState(sourceId, policy,
            SourceAvailability(sourceId, packageInfo.manifest.version.original, admitOwner, generation))
        if (!admitOwner) return
        val synchronizedPolicy = checkNotNull(libraryRepository.sourceRemotePolicy(sourceId))
        withContext(Dispatchers.Main.immediate) {
            sourcePolicies = sourcePolicies + (sourceId to synchronizedPolicy)
        }
    }

    private suspend fun recoverJournal(): Unit = withContext(NonCancellable + Dispatchers.IO) {
        if (store.recoveryPending()) credentials.withMutation {
            installer.recoverActivation(::restoreActivationState)
        }
    }

    private suspend fun recoverActivation(target: String? = null, resumeTransfers: Boolean = true): List<SourceId> =
        withContext(NonCancellable + Dispatchers.IO) {
            recoverJournal()
            // Always consult durable repository floors. A targeted read does not rebuild
            // the catalog UI or enumerate unrelated installed archives and handovers.
            val sources = if (target == null) {
                catalog.restoreCache()
                store.installedSourceIds()
            } else {
                refreshPublisherKeys()
                listOfNotNull(runCatching { SourceId(target) }.getOrNull())
            }
            if (resumeTransfers) for (sourceId in sources) {
                resumePendingTransfer(sourceId)?.let { synchronizeVerifiedPackage(it) }
            }
            sources
        }

    private fun refreshPublisherKeys() {
        fun refresh(client: OfficialRepositoryClient) {
            try { client.cached() } catch (_: RepositoryCatalogException) {
                // cached() already installed restrictive trust for the failed root.
            }
        }
        repositoryClient?.let(::refresh)
        subscriptions.activeClients().values.forEach(::refresh)
    }

    private suspend fun resumePendingTransfer(sourceId: SourceId): VerifiedHxpPackage? {
        if (!transferPending(sourceId.value)) return null
        return try {
            val intent = credentials.pendingSignerTransfer(sourceId.value) ?: return null
            resumeSignerTransfer(sourceId, intent)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The authenticated intent still fences this source. Failure cannot block unrelated installs.
            null
        }
    }

    private fun transferPending(sourceId: String): Boolean =
        credentials.handoverState(sourceId).kind == SourceCredentialHandoverKind.PROMOTING

    private suspend fun resumeSignerTransfer(source: org.tsuyomi.shared.sourcecontract.SourceId,
        initial: SourceCredentialTransferIntent): VerifiedHxpPackage {
        val installed = checkNotNull(installer.readVerifiedActive(source))
        check(OfficialRepositoryConfiguration.isTrusted(installed, publisherKeys, packageTrust) &&
            installed.packageSha256 == initial.installationId && SourceGatewayFactory.handoverBinding(installed) == initial.newBinding)
        // A crash after journal clearance may have preceded even the first Room write.
        if (initial.step == SourceCredentialTransferStep.ROOM) synchronizeVerifiedPackage(installed, admitOwner = false)
        completeOwnerMigration(context, credentials, libraryRepository, initial)
        return installed
    }

    private fun disclosedTransfer(prepared: PreparedExtensionInstall): DisclosedTransfer? {
        val next = SourceGatewayFactory.handoverBinding(prepared.candidate)
        val state = credentials.handoverState(next.sourceId)
        if (state.kind != SourceCredentialHandoverKind.READY) return null
        val old = prepared.active?.let(SourceGatewayFactory::handoverBinding) ?: state.binding ?: return null
        if (old.publisherSha256 == next.publisherSha256 || state.binding != null && state.binding != old) return null
        val owner = try {
            if (state.binding != null) {
                SourceGatewayFactory.deriveDurableOwner(old.sourceId, old.publisherSha256, state.stableUid, state.privatePartition)
            } else {
                SourceGatewayFactory.durableOwner(context, requireNotNull(prepared.active))
            }
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            return null
        }
        return DisclosedTransfer(old, state.generation, owner)
    }

    private fun activationOrigins(prepared: PreparedExtensionInstall): List<HttpsOrigin> {
        val source = prepared.candidate.manifest.sourceId.value
        return (SourceGatewayFactory.retainedSessionOrigins(context, source) +
            credentials.handoverState(source).binding?.origins.orEmpty().map(::HttpsOrigin) +
            prepared.active?.manifest?.capabilities?.cookies?.origins.orEmpty() +
            prepared.candidate.manifest.capabilities.cookies.origins).sortedBy { it.canonical }
    }

    private suspend fun snapshotActivationState(prepared: PreparedExtensionInstall): ByteArray = withContext(Dispatchers.IO) {
        val source = prepared.candidate.manifest.sourceId.value
        val policy = libraryRepository.sourceRemotePolicy(source)
        val availability = libraryRepository.sourceAvailability(source)
        val selected = persistedActiveSourceId()?.value.orEmpty()
        // Finish or reject a staged recovery before capturing any of its individual origin files.
        val handover = credentials.handoverActivationSnapshot(source, SourceGatewayFactory.handoverBinding(prepared.candidate))
        val origins = activationOrigins(prepared)
        java.io.ByteArrayOutputStream().use { bytes ->
            java.io.DataOutputStream(bytes).use { data ->
                data.writeInt(2); data.writeUTF(selected)
                data.writeUTF(credentials.activationPrivatePartition(source))
                data.writeUTF(SourceGatewayFactory.sessionOwnerSnapshot(context, source).orEmpty())
                val trust = packageTrust.activationSnapshot(); data.writeInt(trust.size); data.write(trust)
                data.writeInt(origins.size)
                for (origin in origins) {
                    data.writeUTF(origin.canonical)
                    val credential = credentialStore.activationSnapshot(SourceCredentialPartition(source, origin))
                    data.writeInt(credential.size); data.write(credential)
                }
                data.writeBoolean(policy != null)
                if (policy != null) {
                    data.writeUTF(policy.trustedPublisherFingerprint); data.writeUTF(policy.capabilitySetFingerprint); data.writeUTF(policy.approvedOrigin)
                    data.writeBoolean(policy.sourceEnabled); data.writeBoolean(policy.favoritesPullEnabled)
                    data.writeLong(policy.sourceEnabledRevision); data.writeLong(policy.favoritesPullRevision)
                }
                data.writeBoolean(availability != null)
                if (availability != null) {
                    data.writeUTF(availability.verifiedVersion.orEmpty()); data.writeBoolean(availability.available); data.writeLong(availability.generation)
                }
                data.writeInt(handover?.size ?: -1)
                if (handover != null) data.write(handover)
            }
            bytes.toByteArray()
        }
    }

    private suspend fun restoreActivationState(source: org.tsuyomi.shared.sourcecontract.SourceId, bytes: ByteArray) {
        val input = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
        input.use { data ->
            val version = data.readInt()
            require(version == 1 || version == 2)
            val selected = data.readUTF().takeIf(String::isNotEmpty)
            SourceGatewayFactory.restorePrivatePartition(context, source.value, data.readUTF())
            SourceGatewayFactory.restoreSessionOwnerSnapshot(context, source.value, data.readUTF().takeIf(String::isNotEmpty))
            fun record(): ByteArray {
                val length = data.readInt(); require(length in 0..bytes.size)
                return ByteArray(length).also(data::readFully)
            }
            packageTrust.restoreActivationSnapshot(record())
            val count = data.readInt(); require(count in 0..128)
            repeat(count) {
                val origin = org.tsuyomi.shared.sourcecontract.HttpsOrigin(data.readUTF())
                credentialStore.restoreActivationSnapshot(SourceCredentialPartition(source.value, origin), record())
            }
            val policy = if (!data.readBoolean()) null else SourceRemotePolicy(source.value,
                data.readUTF(), data.readUTF(), data.readUTF(), data.readBoolean(), data.readBoolean(), data.readLong(), data.readLong())
            val availability = if (!data.readBoolean()) null else SourceAvailability(source.value,
                data.readUTF().takeIf(String::isNotEmpty), data.readBoolean(), data.readLong())
            // Only a real v1 snapshot predates the journal. A truncated v2 record is not absence.
            val handover = if (version == 1) null else when (val size = data.readInt()) {
                -1 -> null
                else -> {
                    require(size in 1..data.available())
                    ByteArray(size).also(data::readFully)
                }
            }
            require(data.read() == -1)
            libraryRepository.restoreSourceActivationState(source.value, policy, availability)
            persistActiveSource(selected)
            // Restore visibility last, after the exact origin records and app state are back.
            credentials.restoreHandoverActivationSnapshot(source.value, handover)
            val restoredSelected = selected?.let(::readTrusted)
            val restoredSource = if (selected == source.value) restoredSelected else readTrusted(source.value)
            withContext(Dispatchers.Main.immediate) {
                sourcePolicies = if (policy == null) sourcePolicies - source.value else sourcePolicies + (source.value to policy)
                // Cold restoration publishes the recovered selection only after policy sync.
                if (installedLoaded) {
                    selectedPackage = restoredSelected
                    val prior = installedPackages.filterNot { it.manifest.sourceId == source }
                    publishManagement((prior + listOfNotNull(restoredSource)).sortedBy { it.manifest.displayName }, unavailableSourceIds)
                }
            }
        }
    }

    private fun rememberCompatibleContent(packageInfo: VerifiedHxpPackage) {
        if (!SourceGatewayFactory.canUseOwner(context, packageInfo)) return
        try {
            SourceGatewayFactory.rememberSessionOwner(context, packageInfo)
            val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
            val normalized = NormalizedSourceStore(context)
            if (packageInfo.sourcePolicy != null) normalized.bindAuthority(owner, SourceSearchStore.digest(
                "${packageInfo.packageSha256}\u0000${packageInfo.effectiveGrantFingerprint}\u0000${SourceGatewayFactory.searchCredentialAuthority(context, packageInfo)}\u0000${SourceGatewayFactory.credentialStorageRevision(context, packageInfo)}"))
            normalized.bindHomeOwner(packageInfo.manifest.sourceId.value, packageInfo.packageSha256,
                SourceGatewayFactory.legacyMediaCredentialRevision(context, packageInfo), owner)
            normalized.bindHomeOwner(packageInfo.manifest.sourceId.value, packageInfo.packageSha256,
                SourceGatewayFactory.mediaCredentialRevision(context, packageInfo), owner)
            org.tsuyomi.core.media.api.CoverRepositoryFactory.migrateOwnedBytes(context, packageInfo.manifest.sourceId.value,
                packageInfo.packageSha256, SourceGatewayFactory.mediaCredentialRevision(context, packageInfo), owner)
            org.tsuyomi.core.media.api.CoverRepositoryFactory.migrateOwnedBytes(context, packageInfo.manifest.sourceId.value,
                packageInfo.packageSha256, SourceGatewayFactory.legacyMediaCredentialRevision(context, packageInfo), owner)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
            // A retired or conflicted legacy credential cannot seed a compatible owner migration.
        }
    }

    private fun applySessionChoice(prepared: PreparedExtensionInstall, choice: BrowseSessionChoice?) {
        val next = prepared.candidate
        val previous = prepared.active
        val source = next.manifest.sourceId.value
        val state = credentials.handoverState(source)
        val binding = SourceGatewayFactory.handoverBinding(next)
        if (!prepared.requiresPublisherTransition && !prepared.isLegacyMigration) {
            // A verified same-publisher update may retain READY custody only for the same origins.
            // Incomplete generations stay isolated; a new handover is needed to use changed grants.
            if (state.binding != null && previous != null &&
                state.binding == SourceGatewayFactory.handoverBinding(previous) && state.binding != binding) {
                credentials.rebindReadyHandover(binding, state.generation)
            }
            return
        }
        check(choice == BrowseSessionChoice.CLEAR)
        check(credentials.clearHandover(binding, state.generation, activationOrigins(prepared).mapTo(mutableSetOf()) { it.canonical }))
        SourceGatewayFactory.restoreSessionOwnerSnapshot(context, source, null)
    }
    private fun copyToBoundedStaging(uri: Uri, resolver: ContentResolver): File {
        require(stagingDirectory.isDirectory || stagingDirectory.mkdirs()) { "Cannot create HXP staging directory" }
        val target = File.createTempFile("candidate-", ".hxp", stagingDirectory)
        try {
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_ARCHIVE_BYTES) throw IllegalArgumentException("Archive exceeds limit")
                        output.write(buffer, 0, count)
                    }
                }
            } ?: throw IllegalArgumentException("Unable to open document")
            return target
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }

    internal companion object {
        fun createStore(context: Context): InstalledExtensionStore = InstalledExtensionStore(
            QuotaFileStore(
                roots = StorageRoots.from(context), root = StorageRoot.NO_BACKUP, namespace = "extensions",
                quota = StorageQuota(maxBytes = 64L * 1024 * 1024, maxEntries = 16),
            ),
        )

        // All controller instances share the app's mutation lock; another publication retires old dialogs.
        private val managementEpoch = AtomicLong()
        private const val MAX_ARCHIVE_BYTES = 16L * 1024 * 1024
        private val ActiveSourceIdKey = stringPreferencesKey("source.active-id")
    }
}

private fun ResourceLimit.toBrowseResourceLimit(): BrowseResourceLimit = when (this) {
    ResourceLimit.MAX_EXECUTION_WALL_TIME_MS -> BrowseResourceLimit.MAX_EXECUTION_WALL_TIME_MS
    ResourceLimit.MAX_MEMORY_BYTES -> BrowseResourceLimit.MAX_MEMORY_BYTES
    ResourceLimit.STORAGE_QUOTA_BYTES -> BrowseResourceLimit.STORAGE_QUOTA_BYTES
    ResourceLimit.NETWORK_CONCURRENT_REQUESTS -> BrowseResourceLimit.NETWORK_CONCURRENT_REQUESTS
    ResourceLimit.NETWORK_REQUEST_TIMEOUT_MS -> BrowseResourceLimit.NETWORK_REQUEST_TIMEOUT_MS
    ResourceLimit.NETWORK_RESPONSE_BYTES -> BrowseResourceLimit.NETWORK_RESPONSE_BYTES
    ResourceLimit.FORUM_MAX_CANDIDATES -> BrowseResourceLimit.FORUM_MAX_CANDIDATES
    ResourceLimit.FORUM_MAX_DISTINCT_PAGES_PER_BUILD -> BrowseResourceLimit.FORUM_MAX_DISTINCT_PAGES_PER_BUILD
    ResourceLimit.FORUM_MAX_PHYSICAL_PAGES_PER_SPAN -> BrowseResourceLimit.FORUM_MAX_PHYSICAL_PAGES_PER_SPAN
    ResourceLimit.FORUM_MAX_POSTS_PER_OPERATION -> BrowseResourceLimit.FORUM_MAX_POSTS_PER_OPERATION
    ResourceLimit.FORUM_MAX_NORMALIZED_BYTES_PER_OPERATION -> BrowseResourceLimit.FORUM_MAX_NORMALIZED_BYTES_PER_OPERATION
    ResourceLimit.FORUM_DEADLINE_MS -> BrowseResourceLimit.FORUM_DEADLINE_MS
}

/** Both callers have fenced this exact installed package. Persist each step only after its work commits. */
internal suspend fun completeOwnerMigration(
    context: Context,
    credentials: SourceCredentialStore,
    libraryRepository: RoomLibraryRepository,
    initial: SourceCredentialTransferIntent,
    uninterruptedGeneration: String? = null,
) {
    val source = initial.oldBinding.sourceId
    var intent = initial
    while (true) {
        when (intent.step) {
            SourceCredentialTransferStep.ROOM -> libraryRepository.transferSignerMirror(source,
                intent.oldOwner, intent.newOwner, intent.privatePartition, intent.fromLegacySession)
            SourceCredentialTransferStep.NORMALIZED -> NormalizedSourceStore(context).transferSignerOwner(
                source, intent.oldBinding.packageSha256, intent.oldBinding.authorization, intent.oldOwner, intent.newOwner)
            SourceCredentialTransferStep.COVERS -> org.tsuyomi.core.media.api.CoverRepositoryFactory.migrateOwnedBytes(
                context, source, intent.oldBinding.packageSha256, "", intent.newOwner, previousOwner = intent.oldOwner)
            SourceCredentialTransferStep.CREDENTIALS -> {
                check(credentials.finishSignerTransfer(intent, uninterruptedGeneration))
                org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(source)
                return
            }
        }
        intent = checkNotNull(credentials.advanceSignerTransfer(intent))
    }
}
