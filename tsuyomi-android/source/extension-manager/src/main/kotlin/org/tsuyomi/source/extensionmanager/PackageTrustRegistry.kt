/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.UUID
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Admission boundary between a verified package and executable installed code.
 *
 * A signed v1 archive authenticates a publisher; an unsigned v2 archive does not. Implementations
 * decide whether the exact verified bytes have explicit execution consent.
 */
fun interface PackageExecutionTrust {
    @Throws(ExtensionInstallException::class)
    fun requireExecutable(packageInfo: VerifiedHxpPackage)
    /** A persisted source pin may require visible approval after uninstall. */
    fun requiresPublisherTransition(packageInfo: VerifiedHxpPackage): Boolean = false

    /** Fail before replacing active bytes if a pin changed since preparation. */
    fun requireActivation(prepared: PreparedExtensionInstall) {}
    fun cancelApproval(prepared: PreparedExtensionInstall) {}
}

/** Optional durable identity commit called only after an archive replacement succeeds. */
interface PackageActivationTrust : PackageExecutionTrust {
    fun activationSucceeded(prepared: PreparedExtensionInstall)
}

/** Default-safe gate for callers that do not persist user-added package approvals. */
object BuiltInPackageExecutionTrust : PackageExecutionTrust {
    override fun requireExecutable(packageInfo: VerifiedHxpPackage) {
        if (packageInfo.publisherTrust == PublisherTrust.USER_ADDED || packageInfo.publisherTrust == PublisherTrust.LOCAL_UNSIGNED) {
            throw ExtensionInstallException(ExtensionInstallError.PACKAGE_GRANT_REQUIRED)
        }
    }
}

/** A bounded, untrusted manifest identity shown while requesting a local publisher key. */
data class LocalPublisherIdentity(val keyId: String)

/** Result of a full cryptographic verification with a not-yet-persisted, user-entered key. */
data class VerifiedUserAddedArchive(
    val packageInfo: VerifiedHxpPackage,
    val publisher: PublisherKey,
)

/** Durable approval tied to one source, publisher identity, and complete archive digest. */
data class PackageExecutionGrant(
    val sourceId: String,
    val publisherKeyId: String,
    val publisherFingerprint: String,
    val packageSha256: String,
    val effectiveGrantFingerprint: String? = null,
)

/** No publisher is asserted: the complete archive hash binds local consent to exact bytes. */
data class LocalUnsignedExecutionGrant(
    val sourceId: String,
    val packageSha256: String,
    val capabilityGrantFingerprint: String,
    val effectiveGrantFingerprint: String? = null,
)

enum class PackageTrustError {
    INVALID_PUBLIC_KEY,
    PUBLISHER_KEY_CONFLICT,
    SOURCE_IDENTITY_CONFLICT,
    INVALID_STATE,
    STORAGE_UNAVAILABLE,
    PUBLISHER_TRANSITION_REQUIRES_CONFIRMATION,
    LOCAL_FILE_REQUIRED,
}

class PackageTrustException(
    val error: PackageTrustError,
    cause: Throwable? = null,
) : Exception(error.name, cause)

/**
 * Persistent exact-package grants and source-identity pins. Uninstall does not erase a pin; an
 * approved transition moves the old signed pin to history instead of laundering it into an
 * unsigned publisher identity. No grant authorizes another archive or future bytes. Repository
 * roots remain owned by authenticated catalog caches, not this registry.
 */
class PackageTrustRegistry(
    storageDirectory: File,
    private val hostApiVersion: SemanticVersion = HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION,
) : PackageActivationTrust {
    private val directory = storageDirectory.canonicalFile
    private val stateFile: File
    private val lockFile: File
    /** In-memory only until the approved local archive replaces the active bytes. */
    private val pendingUnsigned = IdentityHashMap<PreparedExtensionInstall, LocalUnsignedExecutionGrant>()
    private val pendingSigned = IdentityHashMap<PreparedExtensionInstall, PendingSignedApproval>()

    @Volatile
    private var snapshot = Snapshot.empty()

    /** User-entered keys retained only after the explicitly approved archive activates. */
    val publisherKeys: PublisherKeyResolver = object : PublisherKeyResolver {
        override fun resolve(keyId: String): PublisherKey? = snapshot.keys[keyId]
        override fun isRevokedFingerprint(fingerprint: String): Boolean = false
        override fun isRevokedPackage(packageSha256: String): Boolean = false
    }

    init {
        val created = !directory.isDirectory
        require(!created || directory.mkdirs() || directory.isDirectory) { "Package trust storage is unavailable" }
        stateFile = File(directory, STATE_FILE_NAME).canonicalFile
        lockFile = File(directory, LOCK_FILE_NAME).canonicalFile
        require(stateFile.parentFile == directory && lockFile.parentFile == directory) { "Package trust path is invalid" }
        reload()
    }

    /** Re-reads persistent grants after another app component has changed them. */
    fun reload() {
        snapshot = transaction { state -> state.toSnapshot() }
    }

    /** Short-lived installer journal only; no new grants or publisher consent are manufactured. */
    fun activationSnapshot(): ByteArray = transaction { it.encode().encodeToByteArray() }

    fun restoreActivationSnapshot(bytes: ByteArray) {
        val restored = PackageTrustState.decode(bytes.decodeToString()).validated()
        snapshot = transaction { writeState(restored); restored.toSnapshot() }
    }

    /**
     * Extracts only the manifest key ID through bounded archive inspection. The result is not a
     * signature verdict and must never be treated as an approval or trusted key declaration.
     */
    fun inspectLocalArchive(candidateFile: File, verifier: HxpArchiveVerifier): LocalPublisherIdentity =
        LocalPublisherIdentity(verifier.inspectPublisherKeyId(candidateFile))

    /**
     * Verifies the complete HXP archive with a raw Ed25519 key supplied for the displayed key ID.
     * The ephemeral key is never persisted here; [approve] performs persistence after visible
     * package consent.
     */
    fun verifyUserAddedArchive(
        candidateFile: File,
        keyId: String,
        encodedPublicKey: String,
        additionalTrust: PublisherKeyResolver,
    ): VerifiedUserAddedArchive {
        val key = try {
            PublisherKey(
                keyId = keyId,
                publicKey = decodeCanonicalEd25519PublicKey(encodedPublicKey),
                trust = PublisherTrust.USER_ADDED,
            )
        } catch (error: IllegalArgumentException) {
            throw PackageTrustException(PackageTrustError.INVALID_PUBLIC_KEY, error)
        }
        val resolver = CompositePublisherKeyResolver(
            listOf(InMemoryPublisherKeyStore(listOf(key)), additionalTrust),
        )
        val verified = HxpArchiveVerifier(resolver, hostApiVersion).verify(candidateFile)
        if (verified.publisherTrust != PublisherTrust.USER_ADDED || verified.publisherFingerprint != key.fingerprint) {
            throw HxpVerificationException(HxpVerificationError.UNKNOWN_PUBLISHER)
        }
        return VerifiedUserAddedArchive(verified, key)
    }

    override fun requiresPublisherTransition(packageInfo: VerifiedHxpPackage): Boolean = transaction { state ->
        val source = packageInfo.manifest.sourceId.value
        if (packageInfo.publisherTrust == PublisherTrust.LOCAL_UNSIGNED) {
            state.pins.any { it.sourceId == source }
        } else {
            source in state.unsignedPins || state.pins.any { pin ->
                pin.sourceId == source &&
                    (pin.publisherKeyId != packageInfo.manifest.publisherKeyId || pin.publisherFingerprint != packageInfo.publisherFingerprint)
            }
        }
    }

    /** Visible risk consent is pending in memory; neither grant nor pin persists before activation. */
    fun approveLocalUnsigned(
        prepared: PreparedExtensionInstall,
        allowPublisherTransition: Boolean,
    ): LocalUnsignedExecutionGrant {
        val candidate = prepared.candidate
        if (!prepared.localFileImport || prepared.repositoryBinding != null || candidate.publisherTrust != PublisherTrust.LOCAL_UNSIGNED) {
            throw PackageTrustException(PackageTrustError.LOCAL_FILE_REQUIRED)
        }
        val checked = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()), hostApiVersion).verify(candidate.archiveBytes)
        if (checked.publisherTrust != PublisherTrust.LOCAL_UNSIGNED || checked.manifest != candidate.manifest ||
            checked.packageSha256 != candidate.packageSha256 || checked.effectiveGrantFingerprint != candidate.effectiveGrantFingerprint
        ) throw PackageTrustException(PackageTrustError.INVALID_STATE)
        val grant = LocalUnsignedExecutionGrant(candidate.manifest.sourceId.value, candidate.packageSha256,
            prepared.capabilityGrantFingerprint, candidate.effectiveGrantFingerprint)
        transaction { state ->
            val transitioning = state.pins.any { it.sourceId == grant.sourceId }
            if (transitioning && !allowPublisherTransition) {
                throw PackageTrustException(PackageTrustError.PUBLISHER_TRANSITION_REQUIRES_CONFIRMATION)
            }
            if (transitioning != prepared.requiresPublisherTransition) throw PackageTrustException(PackageTrustError.INVALID_STATE)
        }
        synchronized(pendingUnsigned) { pendingUnsigned[prepared] = grant }
        return grant
    }

    override fun cancelApproval(prepared: PreparedExtensionInstall) {
        synchronized(pendingUnsigned) { pendingUnsigned.remove(prepared) }
        synchronized(pendingSigned) { pendingSigned.remove(prepared) }
    }

    override fun requireActivation(prepared: PreparedExtensionInstall) {
        if (prepared.candidate.publisherTrust != PublisherTrust.LOCAL_UNSIGNED) {
            transaction { state -> requirePendingSignedApproval(prepared, state) }
            return
        }
        val grant = synchronized(pendingUnsigned) { pendingUnsigned[prepared] }
            ?: throw ExtensionInstallException(ExtensionInstallError.PACKAGE_GRANT_REQUIRED)
        if (grant.sourceId != prepared.candidate.manifest.sourceId.value ||
            grant.packageSha256 != prepared.candidate.packageSha256 ||
            grant.capabilityGrantFingerprint != prepared.capabilityGrantFingerprint
        ) throw ExtensionInstallException(ExtensionInstallError.APPROVAL_MISMATCH)
        transaction { state ->
            val transitioning = state.pins.any { it.sourceId == grant.sourceId }
            if (transitioning != prepared.requiresPublisherTransition) {
                throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
            }
        }
    }

    /**
     * Records visible consent for one exact package. Set [retainPublisherKey] only for a local key
     * that [verifyUserAddedArchive] has verified; repository publishers remain rooted in their
     * authenticated catalog cache and must not be duplicated as a second user authority.
     */
    fun approve(
        prepared: PreparedExtensionInstall,
        publisher: PublisherKey,
        retainPublisherKey: Boolean = false,
        allowPublisherTransition: Boolean = false,
    ): PackageExecutionGrant {
        val candidate = prepared.candidate
        if (publisher.keyId != candidate.manifest.publisherKeyId ||
            publisher.fingerprint != candidate.publisherFingerprint ||
            publisher.trust != candidate.publisherTrust
        ) {
            throw PackageTrustException(PackageTrustError.PUBLISHER_KEY_CONFLICT)
        }
        val grant = PackageExecutionGrant(
            sourceId = candidate.manifest.sourceId.value,
            publisherKeyId = publisher.keyId,
            publisherFingerprint = publisher.fingerprint,
            packageSha256 = candidate.packageSha256,
            effectiveGrantFingerprint = candidate.effectiveGrantFingerprint,
        )
        val approvedPublisher = publisher
        if (candidate.publisherTrust == PublisherTrust.USER_ADDED ||
            prepared.requiresPublisherTransition && !prepared.isLegacyMigration
        ) {
            val checked = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(approvedPublisher)), hostApiVersion).verify(candidate.archiveBytes)
            if (checked.packageSha256 != grant.packageSha256 || checked.manifest != candidate.manifest ||
                checked.publisherFingerprint != grant.publisherFingerprint || checked.publisherTrust != candidate.publisherTrust ||
                checked.effectiveGrantFingerprint != grant.effectiveGrantFingerprint
            ) throw PackageTrustException(PackageTrustError.INVALID_STATE)
        }
        snapshot = transaction { state ->
            val encodedKey = Base64.getEncoder().encodeToString(approvedPublisher.publicKey)
            val existingKey = state.keys.singleOrNull { it.keyId == approvedPublisher.keyId }
            if (retainPublisherKey && existingKey != null && existingKey.publicKey != encodedKey) {
                throw PackageTrustException(PackageTrustError.PUBLISHER_KEY_CONFLICT)
            }
            val unsignedOrigin = grant.sourceId in state.unsignedPins
            val pin = state.pins.singleOrNull { it.sourceId == grant.sourceId }
            val pinChangesPublisher = pin != null &&
                (pin.publisherKeyId != grant.publisherKeyId || pin.publisherFingerprint != grant.publisherFingerprint)
            val localTransition = unsignedOrigin || pinChangesPublisher && !prepared.isLegacyMigration
            if (localTransition && (!prepared.requiresPublisherTransition || !allowPublisherTransition))
                throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
            if (unsignedOrigin && prepared.isLegacyMigration ||
                pinChangesPublisher && !localTransition && candidate.publisherTrust != PublisherTrust.BUILT_IN_OFFICIAL
            ) throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
            if (prepared.requiresPublisherTransition != localTransition) throw PackageTrustException(PackageTrustError.INVALID_STATE)
            if (localTransition || candidate.publisherTrust == PublisherTrust.USER_ADDED) {
                synchronized(pendingSigned) {
                    pendingSigned[prepared] = PendingSignedApproval(
                        grant, approvedPublisher, retainPublisherKey, prepared.capabilityGrantFingerprint, pin, unsignedOrigin,
                    )
                }
                return@transaction state.toSnapshot()
            }
            val migrationReceipt = if (pinChangesPublisher) {
                StoredMigrationReceipt(
                    sourceId = grant.sourceId,
                    fromPublisherKeyId = pin.publisherKeyId,
                    fromPublisherFingerprint = pin.publisherFingerprint,
                    toPublisherKeyId = grant.publisherKeyId,
                    toPublisherFingerprint = grant.publisherFingerprint,
                    packageSha256 = grant.packageSha256,
                )
            } else {
                null
            }
            val next = state.copy(
                migrationReceipts = if (migrationReceipt != null && state.migrationReceipts.none { it == migrationReceipt }) {
                    state.migrationReceipts + migrationReceipt
                } else {
                    state.migrationReceipts
                },
            ).validated()
            writeState(next)
            next.toSnapshot()
        }
        return grant
    }

    override fun activationSucceeded(prepared: PreparedExtensionInstall) {
        snapshot = transaction { state ->
            val candidate = prepared.candidate
            if (candidate.publisherTrust == PublisherTrust.LOCAL_UNSIGNED) {
                val grant = synchronized(pendingUnsigned) { pendingUnsigned[prepared] }
                    ?: throw PackageTrustException(PackageTrustError.INVALID_STATE)
                val currentPin = state.pins.singleOrNull { it.sourceId == grant.sourceId }
                if (grant.packageSha256 != candidate.packageSha256 ||
                    grant.capabilityGrantFingerprint != prepared.capabilityGrantFingerprint ||
                    (currentPin != null) != prepared.requiresPublisherTransition
                ) throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
                val next = state.copy(
                    pins = state.pins.filterNot { it.sourceId == grant.sourceId },
                    unsignedPins = state.unsignedPins + grant.sourceId,
                    pinHistory = if (currentPin != null && currentPin !in state.pinHistory) state.pinHistory + currentPin else state.pinHistory,
                    unsignedGrants = if (grant !in state.unsignedGrants) state.unsignedGrants + grant else state.unsignedGrants,
                ).validated()
                writeState(next)
                synchronized(pendingUnsigned) { pendingUnsigned.remove(prepared) }
                return@transaction next.toSnapshot()
            }
            val pendingApproval = requirePendingSignedApproval(prepared, state)
            val signedReturn = candidate.manifest.sourceId.value in state.unsignedPins
            val pin = state.pins.singleOrNull { it.sourceId == candidate.manifest.sourceId.value }
            val changesPublisher = pin != null &&
                (pin.publisherKeyId != candidate.manifest.publisherKeyId || pin.publisherFingerprint != candidate.publisherFingerprint)
            if (pin == null || changesPublisher || pendingApproval != null) {
                val next = state.copy(
                    pins = state.pins.filterNot { it.sourceId == candidate.manifest.sourceId.value } + StoredSourcePin(
                        sourceId = candidate.manifest.sourceId.value,
                        publisherKeyId = requireNotNull(candidate.manifest.publisherKeyId),
                        publisherFingerprint = requireNotNull(candidate.publisherFingerprint),
                    ),
                    keys = if (pendingApproval?.retainPublisherKey == true && candidate.publisherTrust == PublisherTrust.USER_ADDED) {
                        val encoded = Base64.getEncoder().encodeToString(pendingApproval.publisher.publicKey)
                        val previous = state.keys.singleOrNull { it.keyId == pendingApproval.publisher.keyId }
                        if (previous != null && previous.publicKey != encoded) throw PackageTrustException(PackageTrustError.PUBLISHER_KEY_CONFLICT)
                        if (previous == null) state.keys + StoredUserPublisherKey(pendingApproval.publisher.keyId, encoded) else state.keys
                    } else state.keys,
                    grants = if (pendingApproval != null &&
                        state.grants.none { it.matches(pendingApproval.grant) }
                    ) state.grants + StoredPackageGrant.from(pendingApproval.grant) else state.grants,
                    pinHistory = if (changesPublisher && pin != null && pin !in state.pinHistory) state.pinHistory + pin else state.pinHistory,
                    unsignedPins = state.unsignedPins - candidate.manifest.sourceId.value,
                    unsignedHistory = if (signedReturn) state.unsignedHistory + candidate.manifest.sourceId.value else state.unsignedHistory,
                    migrationReceipts = state.migrationReceipts.filterNot { it.matchesCandidate(candidate) },
                ).validated()
                writeState(next)
                synchronized(pendingSigned) { pendingSigned.remove(prepared) }
                next.toSnapshot()
            } else {
                state.toSnapshot()
            }
        }
    }

    /**
     * Retains an identity before app-owned uninstall. A differing key is accepted only when this
     * verified active archive matches a durable, explicitly approved migration receipt, allowing
     * recovery if a process died after swapping the archive but before pin persistence.
     */
    fun pinInstalled(packageInfo: VerifiedHxpPackage, publisher: PublisherKey) {
        if (publisher.keyId != packageInfo.manifest.publisherKeyId || publisher.fingerprint != packageInfo.publisherFingerprint) {
            throw PackageTrustException(PackageTrustError.PUBLISHER_KEY_CONFLICT)
        }
        snapshot = transaction { state ->
            if (packageInfo.manifest.sourceId.value in state.unsignedPins) {
                throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
            }
            val pin = state.pins.singleOrNull { it.sourceId == packageInfo.manifest.sourceId.value }
            val changesPublisher = pin != null &&
                (pin.publisherKeyId != publisher.keyId || pin.publisherFingerprint != publisher.fingerprint)
            if (changesPublisher && !state.migrationReceipts.any { it.matches(pin, packageInfo) }) {
                throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
            }
            if (pin == null || changesPublisher) {
                val next = state.copy(
                    pins = state.pins.filterNot { it.sourceId == packageInfo.manifest.sourceId.value } + StoredSourcePin(
                        sourceId = packageInfo.manifest.sourceId.value,
                        publisherKeyId = publisher.keyId,
                        publisherFingerprint = publisher.fingerprint,
                    ),
                    pinHistory = if (changesPublisher && pin != null && pin !in state.pinHistory) state.pinHistory + pin else state.pinHistory,
                    migrationReceipts = state.migrationReceipts.filterNot { it.matchesCandidate(packageInfo) },
                ).validated()
                writeState(next)
                next.toSnapshot()
            } else {
                state.toSnapshot()
            }
        }
    }

    /** Removal of unverifiable bytes must not invent or discard a possibly uncommitted identity. */
    fun requireRetainedIdentityForRemoval(sourceId: org.tsuyomi.shared.sourcecontract.SourceId) {
        transaction { state ->
            val source = sourceId.value
            if (state.migrationReceipts.any { it.sourceId == source } ||
                state.pins.none { it.sourceId == source } && source !in state.unsignedPins
            ) throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
        }
    }

    /** Only exact consented unsigned bytes are executable, never future bytes with matching metadata. */
    fun isApproved(packageInfo: VerifiedHxpPackage): Boolean {
        val snapshot = this.snapshot
        if (packageInfo.publisherTrust == PublisherTrust.LOCAL_UNSIGNED) {
            return snapshot.unsignedPins.contains(packageInfo.manifest.sourceId.value) &&
                snapshot.unsignedGrants.any {
                    it.sourceId == packageInfo.manifest.sourceId.value && it.packageSha256 == packageInfo.packageSha256 &&
                        it.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint
                }
        }
        if (packageInfo.manifest.sourceId.value in snapshot.unsignedPins) return false
        snapshot.signedPins[packageInfo.manifest.sourceId.value]?.let { pin ->
            if (pin.publisherKeyId != packageInfo.manifest.publisherKeyId ||
                pin.publisherFingerprint != packageInfo.publisherFingerprint
            ) return false
        }
        if (packageInfo.publisherTrust != PublisherTrust.USER_ADDED) return true
        return PackageExecutionGrant(
            sourceId = packageInfo.manifest.sourceId.value,
            publisherKeyId = requireNotNull(packageInfo.manifest.publisherKeyId),
            publisherFingerprint = requireNotNull(packageInfo.publisherFingerprint),
            packageSha256 = packageInfo.packageSha256,
            effectiveGrantFingerprint = packageInfo.effectiveGrantFingerprint,
        ) in snapshot.grants
    }

    override fun requireExecutable(packageInfo: VerifiedHxpPackage) {
        if (isApproved(packageInfo)) return
        if (packageInfo.publisherTrust == PublisherTrust.LOCAL_UNSIGNED && synchronized(pendingUnsigned) {
            pendingUnsigned.values.any {
                it.sourceId == packageInfo.manifest.sourceId.value && it.packageSha256 == packageInfo.packageSha256 &&
                    it.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint
            }
        }) return
        if (packageInfo.publisherTrust != PublisherTrust.LOCAL_UNSIGNED && synchronized(pendingSigned) {
            pendingSigned.values.any { pending ->
                pending.grant.sourceId == packageInfo.manifest.sourceId.value &&
                    pending.grant.publisherKeyId == packageInfo.manifest.publisherKeyId &&
                    pending.grant.publisherFingerprint == packageInfo.publisherFingerprint &&
                    pending.grant.packageSha256 == packageInfo.packageSha256
                    && pending.grant.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint
            }
        }) return
        if (packageInfo.publisherTrust == PublisherTrust.BUILT_IN_OFFICIAL && transaction { state ->
            state.pins.singleOrNull { it.sourceId == packageInfo.manifest.sourceId.value }?.let { pin ->
                state.migrationReceipts.any { it.matches(pin, packageInfo) }
            } == true
        }) return
        throw ExtensionInstallException(ExtensionInstallError.PACKAGE_GRANT_REQUIRED)
    }

    /** The pending object owns consent; matching bytes in another preparation cannot borrow it. */
    private fun requirePendingSignedApproval(
        prepared: PreparedExtensionInstall,
        state: PackageTrustState,
    ): PendingSignedApproval? {
        val candidate = prepared.candidate
        val sourceId = candidate.manifest.sourceId.value
        val pin = state.pins.singleOrNull { it.sourceId == sourceId }
        val unsignedOrigin = sourceId in state.unsignedPins
        val changesPublisher = pin != null &&
            (pin.publisherKeyId != candidate.manifest.publisherKeyId || pin.publisherFingerprint != candidate.publisherFingerprint)
        val pending = synchronized(pendingSigned) { pendingSigned[prepared] }
        if (pending == null) {
            if (unsignedOrigin || prepared.requiresPublisherTransition ||
                changesPublisher && !state.migrationReceipts.any { it.matches(pin, candidate) }
            ) throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
            if (candidate.publisherTrust == PublisherTrust.USER_ADDED && !isApproved(candidate)) {
                throw ExtensionInstallException(ExtensionInstallError.PACKAGE_GRANT_REQUIRED)
            }
            return null
        }
        if (pending.grant.sourceId != sourceId ||
            pending.grant.publisherKeyId != candidate.manifest.publisherKeyId ||
            pending.grant.publisherFingerprint != candidate.publisherFingerprint ||
            pending.grant.packageSha256 != candidate.packageSha256 ||
            pending.grant.effectiveGrantFingerprint != candidate.effectiveGrantFingerprint ||
            pending.publisher.trust != candidate.publisherTrust ||
            pending.capabilityGrantFingerprint != prepared.capabilityGrantFingerprint
        ) throw ExtensionInstallException(ExtensionInstallError.APPROVAL_MISMATCH)
        if (pending.previousPin != pin || pending.unsignedOrigin != unsignedOrigin) {
            throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
        }
        val transitioning = unsignedOrigin || changesPublisher
        if (transitioning != prepared.requiresPublisherTransition || transitioning && prepared.isLegacyMigration)
            throw PackageTrustException(PackageTrustError.SOURCE_IDENTITY_CONFLICT)
        if (pending.retainPublisherKey) {
            val existingKey = state.keys.singleOrNull { it.keyId == pending.publisher.keyId }
            if (existingKey != null && existingKey.publicKey != Base64.getEncoder().encodeToString(pending.publisher.publicKey)) {
                throw PackageTrustException(PackageTrustError.PUBLISHER_KEY_CONFLICT)
            }
        }
        return pending
    }

    private fun <T> transaction(block: (PackageTrustState) -> T): T {
        val monitor = DIRECTORY_LOCKS.computeIfAbsent(directory.path) { Any() }
        return synchronized(monitor) {
            try {
                java.io.RandomAccessFile(lockFile, "rw").channel.use { channel ->
                    val fileLock = channel.lock()
                    try {
                        block(readState())
                    } finally {
                        fileLock.release()
                    }
                }
            } catch (error: PackageTrustException) {
                throw error
            } catch (error: IOException) {
                throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE, error)
            }
        }
    }

    private fun readState(): PackageTrustState {
        if (!stateFile.exists()) return PackageTrustState.empty()
        if (!stateFile.isFile) throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE)
        val bytes = try {
            readBounded(stateFile, MAX_STATE_BYTES)
        } catch (error: IOException) {
            throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE, error)
        }
        return try {
            PackageTrustState.decode(bytes.toString(StandardCharsets.UTF_8)).validated()
        } catch (error: PackageTrustException) {
            throw error
        } catch (error: Throwable) {
            throw PackageTrustException(PackageTrustError.INVALID_STATE, error)
        }
    }

    private fun writeState(state: PackageTrustState) {
        val encoded = state.encode().toByteArray(StandardCharsets.UTF_8)
        if (encoded.size > MAX_STATE_BYTES) throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE)
        val temporary = File(directory, ".${STATE_FILE_NAME}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(encoded)
                output.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                stateFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (error: IOException) {
            throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE, error)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private data class PackageTrustState(
        val version: Int,
        val keys: List<StoredUserPublisherKey>,
        val pins: List<StoredSourcePin>,
        val grants: List<StoredPackageGrant>,
        val migrationReceipts: List<StoredMigrationReceipt> = emptyList(),
        val unsignedPins: Set<String> = emptySet(),
        val unsignedGrants: List<LocalUnsignedExecutionGrant> = emptyList(),
        val pinHistory: List<StoredSourcePin> = emptyList(),
        val unsignedHistory: Set<String> = emptySet(),
    ) {
        fun validated(): PackageTrustState {
            if (version != 1 || keys.size > MAX_KEYS || pins.size + unsignedPins.size > MAX_PINS || grants.size > MAX_GRANTS ||
                unsignedGrants.size > MAX_GRANTS || pinHistory.size > MAX_PINS || unsignedHistory.size > MAX_PINS ||
                migrationReceipts.size > MAX_MIGRATION_RECEIPTS
            ) {
                throw PackageTrustException(PackageTrustError.INVALID_STATE)
            }
            if (keys.map(StoredUserPublisherKey::keyId).toSet().size != keys.size ||
                pins.map(StoredSourcePin::sourceId).toSet().size != pins.size ||
                grants.map { grant ->
                    listOf(grant.sourceId, grant.publisherKeyId, grant.publisherFingerprint, grant.packageSha256)
                }.toSet().size != grants.size ||
                migrationReceipts.toSet().size != migrationReceipts.size ||
                unsignedGrants.toSet().size != unsignedGrants.size || pinHistory.toSet().size != pinHistory.size ||
                pins.any { it.sourceId in unsignedPins }
            ) {
                throw PackageTrustException(PackageTrustError.INVALID_STATE)
            }
            keys.forEach { record ->
                try {
                    PublisherKey(record.keyId, decodeCanonicalEd25519PublicKey(record.publicKey), PublisherTrust.USER_ADDED)
                } catch (error: IllegalArgumentException) {
                    throw PackageTrustException(PackageTrustError.INVALID_STATE, error)
                }
            }
            (pins + pinHistory).forEach { pin ->
                try {
                    org.tsuyomi.shared.sourcecontract.SourceId(pin.sourceId)
                    PublisherKey(pin.publisherKeyId, ByteArray(32), PublisherTrust.USER_ADDED)
                } catch (error: IllegalArgumentException) {
                    throw PackageTrustException(PackageTrustError.INVALID_STATE, error)
                }
                if (!KEY_FINGERPRINT.matches(pin.publisherFingerprint)) throw PackageTrustException(PackageTrustError.INVALID_STATE)
            }
            (unsignedPins + unsignedHistory).forEach { source ->
                try { org.tsuyomi.shared.sourcecontract.SourceId(source) }
                catch (error: IllegalArgumentException) { throw PackageTrustException(PackageTrustError.INVALID_STATE, error) }
            }
            unsignedGrants.forEach { grant ->
                try { org.tsuyomi.shared.sourcecontract.SourceId(grant.sourceId) }
                catch (error: IllegalArgumentException) { throw PackageTrustException(PackageTrustError.INVALID_STATE, error) }
                if (!KEY_FINGERPRINT.matches(grant.packageSha256) || !KEY_FINGERPRINT.matches(grant.capabilityGrantFingerprint) ||
                    grant.effectiveGrantFingerprint?.let { !KEY_FINGERPRINT.matches(it) } == true
                ) {
                    throw PackageTrustException(PackageTrustError.INVALID_STATE)
                }
            }
            grants.forEach { grant ->
                try {
                    org.tsuyomi.shared.sourcecontract.SourceId(grant.sourceId)
                    PublisherKey(grant.publisherKeyId, ByteArray(32), PublisherTrust.USER_ADDED)
                } catch (error: IllegalArgumentException) {
                    throw PackageTrustException(PackageTrustError.INVALID_STATE, error)
                }
                if (!KEY_FINGERPRINT.matches(grant.publisherFingerprint) || !KEY_FINGERPRINT.matches(grant.packageSha256) ||
                    grant.effectiveGrantFingerprint?.let { !KEY_FINGERPRINT.matches(it) } == true
                ) {
                    throw PackageTrustException(PackageTrustError.INVALID_STATE)
                }
            }
            migrationReceipts.forEach { receipt ->
                try {
                    org.tsuyomi.shared.sourcecontract.SourceId(receipt.sourceId)
                    PublisherKey(receipt.fromPublisherKeyId, ByteArray(32), PublisherTrust.BUILT_IN_OFFICIAL)
                    PublisherKey(receipt.toPublisherKeyId, ByteArray(32), PublisherTrust.BUILT_IN_OFFICIAL)
                } catch (error: IllegalArgumentException) {
                    throw PackageTrustException(PackageTrustError.INVALID_STATE, error)
                }
                if (!KEY_FINGERPRINT.matches(receipt.fromPublisherFingerprint) ||
                    !KEY_FINGERPRINT.matches(receipt.toPublisherFingerprint) ||
                    !KEY_FINGERPRINT.matches(receipt.packageSha256)
                ) {
                    throw PackageTrustException(PackageTrustError.INVALID_STATE)
                }
            }
            return copy(
                keys = keys.sortedBy(StoredUserPublisherKey::keyId),
                pins = pins.sortedBy(StoredSourcePin::sourceId),
                grants = grants.sortedWith(compareBy(StoredPackageGrant::sourceId, StoredPackageGrant::publisherFingerprint, StoredPackageGrant::packageSha256)),
                migrationReceipts = migrationReceipts.sortedWith(compareBy(StoredMigrationReceipt::sourceId, StoredMigrationReceipt::packageSha256)),
                unsignedGrants = unsignedGrants.sortedWith(compareBy(LocalUnsignedExecutionGrant::sourceId, LocalUnsignedExecutionGrant::packageSha256)),
                pinHistory = pinHistory.sortedWith(compareBy(StoredSourcePin::sourceId, StoredSourcePin::publisherKeyId)),
            )
        }

        fun encode(): String = buildString {
            append("version:1\n")
            keys.forEach { append("key:").append(it.keyId).append(':').append(it.publicKey).append('\n') }
            pins.forEach {
                append("pin:").append(it.sourceId).append(':').append(it.publisherKeyId).append(':')
                    .append(it.publisherFingerprint).append('\n')
            }
            unsignedPins.sorted().forEach { append("unsigned-pin:").append(it).append('\n') }
            pinHistory.forEach { append("pin-history:").append(it.sourceId).append(':').append(it.publisherKeyId).append(':').append(it.publisherFingerprint).append('\n') }
            unsignedGrants.forEach {
                append("unsigned-grant:").append(it.sourceId).append(':').append(it.packageSha256).append(':').append(it.capabilityGrantFingerprint)
                it.effectiveGrantFingerprint?.let { fingerprint -> append(':').append(fingerprint) }
                append('\n')
            }
            unsignedHistory.sorted().forEach { append("unsigned-history:").append(it).append('\n') }
            grants.forEach {
                append("grant:").append(it.sourceId).append(':').append(it.publisherKeyId).append(':')
                    .append(it.publisherFingerprint).append(':').append(it.packageSha256)
                it.effectiveGrantFingerprint?.let { fingerprint -> append(':').append(fingerprint) }
                append('\n')
            }
            migrationReceipts.forEach {
                append("migration:").append(it.sourceId).append(':').append(it.fromPublisherKeyId).append(':')
                    .append(it.fromPublisherFingerprint).append(':').append(it.toPublisherKeyId).append(':')
                    .append(it.toPublisherFingerprint).append(':').append(it.packageSha256).append('\n')
            }
        }

        fun toSnapshot(): Snapshot = Snapshot(
            keys = keys.associate { record ->
                record.keyId to PublisherKey(record.keyId, decodeCanonicalEd25519PublicKey(record.publicKey), PublisherTrust.USER_ADDED)
            },
            grants = grants.map { grant ->
                PackageExecutionGrant(grant.sourceId, grant.publisherKeyId, grant.publisherFingerprint, grant.packageSha256, grant.effectiveGrantFingerprint)
            }.toSet(),
            unsignedPins = unsignedPins,
            unsignedGrants = unsignedGrants.toSet(),
            signedPins = pins.associateBy(StoredSourcePin::sourceId),
        )

        companion object {
            fun empty() = PackageTrustState(version = 1, keys = emptyList(), pins = emptyList(), grants = emptyList())

            fun decode(text: String): PackageTrustState {
                val lines = text.split('\n')
                if (lines.size < 2 || lines.first() != "version:1" || lines.last() != "") {
                    throw PackageTrustException(PackageTrustError.INVALID_STATE)
                }
                val keys = mutableListOf<StoredUserPublisherKey>()
                val pins = mutableListOf<StoredSourcePin>()
                val grants = mutableListOf<StoredPackageGrant>()
                val migrations = mutableListOf<StoredMigrationReceipt>()
                val unsignedPins = mutableSetOf<String>()
                val unsignedGrants = mutableListOf<LocalUnsignedExecutionGrant>()
                val pinHistory = mutableListOf<StoredSourcePin>()
                val unsignedHistory = mutableSetOf<String>()
                lines.drop(1).dropLast(1).forEach { line ->
                    val fields = line.split(':')
                    when (fields.firstOrNull()) {
                        "key" -> if (fields.size == 3) keys += StoredUserPublisherKey(fields[1], fields[2]) else invalidState()
                        "pin" -> if (fields.size == 4) pins += StoredSourcePin(fields[1], fields[2], fields[3]) else invalidState()
                        "grant" -> if (fields.size in 5..6) grants += StoredPackageGrant(fields[1], fields[2], fields[3], fields[4], fields.getOrNull(5)) else invalidState()
                        "unsigned-pin" -> if (fields.size == 2 && unsignedPins.add(fields[1])) Unit else invalidState()
                        "pin-history" -> if (fields.size == 4) pinHistory += StoredSourcePin(fields[1], fields[2], fields[3]) else invalidState()
                        "unsigned-grant" -> if (fields.size in 4..5) unsignedGrants += LocalUnsignedExecutionGrant(fields[1], fields[2], fields[3], fields.getOrNull(4)) else invalidState()
                        "unsigned-history" -> if (fields.size == 2 && unsignedHistory.add(fields[1])) Unit else invalidState()
                        "migration" -> if (fields.size == 7) migrations += StoredMigrationReceipt(
                            fields[1], fields[2], fields[3], fields[4], fields[5], fields[6],
                        ) else invalidState()
                        else -> invalidState()
                    }
                }
                return PackageTrustState(1, keys, pins, grants, migrations, unsignedPins, unsignedGrants, pinHistory, unsignedHistory)
            }

            private fun invalidState(): Nothing = throw PackageTrustException(PackageTrustError.INVALID_STATE)
        }
    }

    private data class StoredUserPublisherKey(val keyId: String, val publicKey: String)

    private data class StoredSourcePin(
        val sourceId: String,
        val publisherKeyId: String,
        val publisherFingerprint: String,
    )

    private data class StoredPackageGrant(
        val sourceId: String,
        val publisherKeyId: String,
        val publisherFingerprint: String,
        val packageSha256: String,
        val effectiveGrantFingerprint: String? = null,
    ) {
        fun matches(grant: PackageExecutionGrant): Boolean =
            sourceId == grant.sourceId &&
                publisherKeyId == grant.publisherKeyId &&
                publisherFingerprint == grant.publisherFingerprint &&
                packageSha256 == grant.packageSha256
                && effectiveGrantFingerprint == grant.effectiveGrantFingerprint

        companion object {
            fun from(grant: PackageExecutionGrant) = StoredPackageGrant(
                sourceId = grant.sourceId,
                publisherKeyId = grant.publisherKeyId,
                publisherFingerprint = grant.publisherFingerprint,
                packageSha256 = grant.packageSha256,
                effectiveGrantFingerprint = grant.effectiveGrantFingerprint,
            )
        }
    }

    private data class StoredMigrationReceipt(
        val sourceId: String,
        val fromPublisherKeyId: String,
        val fromPublisherFingerprint: String,
        val toPublisherKeyId: String,
        val toPublisherFingerprint: String,
        val packageSha256: String,
    ) {
        fun matches(active: StoredSourcePin, candidate: VerifiedHxpPackage): Boolean =
            sourceId == candidate.manifest.sourceId.value &&
                fromPublisherKeyId == active.publisherKeyId &&
                fromPublisherFingerprint == active.publisherFingerprint &&
                toPublisherKeyId == candidate.manifest.publisherKeyId &&
                toPublisherFingerprint == candidate.publisherFingerprint &&
                packageSha256 == candidate.packageSha256

        fun matchesCandidate(candidate: VerifiedHxpPackage): Boolean =
            sourceId == candidate.manifest.sourceId.value &&
                toPublisherKeyId == candidate.manifest.publisherKeyId &&
                toPublisherFingerprint == candidate.publisherFingerprint &&
                packageSha256 == candidate.packageSha256
    }


    private data class PendingSignedApproval(
        val grant: PackageExecutionGrant,
        val publisher: PublisherKey,
        val retainPublisherKey: Boolean,
        val capabilityGrantFingerprint: String,
        val previousPin: StoredSourcePin?,
        val unsignedOrigin: Boolean,
    )

    private data class Snapshot(
        val keys: Map<String, PublisherKey>,
        val grants: Set<PackageExecutionGrant>,
        val unsignedPins: Set<String>,
        val unsignedGrants: Set<LocalUnsignedExecutionGrant>,
        val signedPins: Map<String, StoredSourcePin>,
    ) {
        companion object {
            fun empty() = Snapshot(emptyMap(), emptySet(), emptySet(), emptySet(), emptyMap())
        }
    }

    private companion object {
        const val STATE_FILE_NAME = "package-trust-v1.state"
        const val LOCK_FILE_NAME = "package-trust-v1.lock"
        const val MAX_STATE_BYTES = 512 * 1024
        const val MAX_KEYS = 128
        const val MAX_PINS = 2_048
        const val MAX_GRANTS = 4_096
        const val MAX_MIGRATION_RECEIPTS = 2_048
        val KEY_FINGERPRINT = Regex("^[a-f0-9]{64}$")
        val DIRECTORY_LOCKS = ConcurrentHashMap<String, Any>()
}
}

/**
 * Combines key authorities by built-in precedence, rejecting conflicting bytes within that tier.
 * Scoped revocations preserve provenance and official root authority through nested resolvers.
 * User-added roots cannot replace or revoke built-in identities.
 */
class CompositePublisherKeyResolver internal constructor(private val authorities: () -> List<PublisherKeyResolver>) : PublisherKeyResolver {
    constructor(resolvers: List<PublisherKeyResolver>) : this({ resolvers }) {
        require(resolvers.isNotEmpty()) { "At least one publisher resolver is required" }
    }

    private val resolvers get() = authorities()

    // Traverse nested composites as one selection: a conflict is not an absent resolver.
    private class Selection {
        var best: PublisherKey? = null
        var conflict = false

        fun collect(resolvers: List<PublisherKeyResolver>, keyId: String) {
            for (resolver in resolvers) {
                if (resolver is CompositePublisherKeyResolver) {
                    collect(resolver.resolvers, keyId)
                    continue
                }
                val key = resolver.resolve(keyId) ?: continue
                val prior = best
                // PublisherTrust is ordered official, test, user; unsigned has no key.
                if (prior == null || key.trust < prior.trust) {
                    best = key
                    conflict = false
                } else if (key.trust == prior.trust && !key.sameMaterial(prior)) {
                    conflict = true
                }
            }
        }
    }

    override val hasGlobalRevocationAuthority: Boolean
        get() = resolvers.any { it.hasGlobalRevocationAuthority }

    override fun isGloballyRevokedPackage(packageSha256: String): Boolean =
        resolvers.any { it.isGloballyRevokedPackage(packageSha256) }

    override fun resolve(keyId: String): PublisherKey? {
        val selection = Selection()
        selection.collect(resolvers, keyId)
        return if (selection.conflict) null else selection.best
    }

    override fun isRevokedPublisher(keyId: String, fingerprint: String): Boolean =
        revoked(keyId, fingerprint, resolve(keyId)?.trust, null)

    override fun isRevokedPackage(packageSha256: String, keyId: String, fingerprint: String): Boolean =
        revoked(keyId, fingerprint, resolve(keyId)?.trust, packageSha256)

    /** Callers without provenance retain conservative, fail-closed behavior. */
    override fun isRevokedFingerprint(fingerprint: String): Boolean = resolvers.any { it.isRevokedFingerprint(fingerprint) }
    override fun isRevokedPackage(packageSha256: String): Boolean = resolvers.any { it.isRevokedPackage(packageSha256) }

    private fun revoked(keyId: String, fingerprint: String, trust: PublisherTrust?, digest: String?): Boolean {
        for (resolver in resolvers) {
            if (resolver is CompositePublisherKeyResolver) {
                if (resolver.revoked(keyId, fingerprint, trust, digest)) return true
                continue
            }
            if (!resolver.hasGlobalRevocationAuthority) {
                val key = resolver.resolve(keyId) ?: continue
                if (key.fingerprint != fingerprint || key.trust != trust) continue
            }
            if (digest == null) {
                if (resolver.isRevokedPublisher(keyId, fingerprint)) return true
            } else if (resolver.isRevokedPackage(digest, keyId, fingerprint)) return true
        }
        return false
    }
}

internal fun decodeCanonicalEd25519PublicKey(value: String): ByteArray {
    if (value.length != 44 || !value.endsWith('=') || value.any { it !in CANONICAL_BASE64_CHARS }) {
        throw IllegalArgumentException("Ed25519 public key must be canonical Base64")
    }
    val decoded = Base64.getDecoder().decode(value)
    require(decoded.size == 32 && Base64.getEncoder().encodeToString(decoded) == value) {
        "Ed25519 public key must be 32 raw bytes"
    }
    return decoded
}

private val CANONICAL_BASE64_CHARS =
    ('A'..'Z').toSet() + ('a'..'z').toSet() + ('0'..'9').toSet() + setOf('+', '/', '=')

private fun readBounded(file: File, maximumBytes: Int): ByteArray = FileInputStream(file).use { input ->
    val output = java.io.ByteArrayOutputStream(minOf(maximumBytes, 16 * 1024))
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (output.size() > maximumBytes - count) throw IOException("State exceeds its bound")
        output.write(buffer, 0, count)
    }
    output.toByteArray()
}
